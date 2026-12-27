/*
 * The org.opensourcephysics.media.xuggle package provides Xuggle
 * services including implementations of the Video and VideoRecorder interfaces.
 *
 * Copyright (c) 2026  Douglas Brown and Wolfgang Christian.
 *
 * This is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This software is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston MA 02111-1307 USA
 * or view the license online at http://www.gnu.org/copyleft/gpl.html
 *
 * For additional information and documentation on Open Source Physics,
 * please see <https://www.compadre.org/osp/>.
 * 
 */
package org.opensourcephysics.media.xuggle;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;

import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;

import org.opensourcephysics.controls.OSPLog;
import org.opensourcephysics.controls.XML;
import org.opensourcephysics.controls.XMLControl;
import org.opensourcephysics.media.core.DoubleArray;
import org.opensourcephysics.media.core.ImageCoordSystem;
import org.opensourcephysics.media.core.IncrementallyLoadable;
import org.opensourcephysics.media.core.Video;
import org.opensourcephysics.media.core.VideoAdapter;
import org.opensourcephysics.media.core.VideoIO;
import org.opensourcephysics.media.mov.MovieFactory;
import org.opensourcephysics.media.mov.MovieVideo;
import org.opensourcephysics.media.mov.SmoothPlayable;

import com.xuggle.xuggler.ICodec;
import com.xuggle.xuggler.IContainer;
import com.xuggle.xuggler.IPacket;
import com.xuggle.xuggler.IPixelFormat;
import com.xuggle.xuggler.IStream;
import com.xuggle.xuggler.IStreamCoder;
import com.xuggle.xuggler.IVideoPicture;
import com.xuggle.xuggler.IVideoResampler;
import com.xuggle.xuggler.video.ConverterFactory;
import com.xuggle.xuggler.video.IConverter;

/**
 * A class to display videos using the Xuggle library. Xuggle in turn uses
 * FFMpeg as its video engine.
 * 
 * Support for B-Frames added by Bob Hanson 2021.01.10. As discussed at
 * https://groups.google.com/g/xuggler-users/c/PNggEjfsBcg by Art Clarke:
 * 
 * <quote> B-frames are frames that, in order to decode, you need P-frames from
 * the future. They are used in the H264 and Theora codecs for more compression,
 * but it means that a future P-frame (with a higher PTS) may show up with a DTS
 * before a past B-frame (with a lower PTS).
 * 
 * and
 * 
 * The trick is that we report the DTS of frames (i.e. when they need to be
 * decoded) not the PTS (presentation time stamps) in the indexes. DTS will
 * always be in-order but PTS will not. </quote>
 * 
 * 
 * Also adds imageCache to improve performance. Initially set to 50 images, but
 * ALWAYS includes any !isComplete() pictures. These images are always
 * precalculated.
 * 
 */
public class XuggleVideo extends MovieVideo implements SmoothPlayable, IncrementallyLoadable {

//	private final static int FRAME = 1;
//	private final static int PREVFRAME = 0;

	static {
		IContainer.make(); // throws exception if xuggle not available
		XuggleThumbnailTool.start();
    	XuggleMovieVideoType.register();
	}

	/**
	 * a cache of images for fast recall; always all incomplete images and up to
	 * CACHE_MAX images total
	 */
	private BufferedImage[] imageCache;

	/**
	 * for debugging, 0, meaning "just the incomplete frames"; for general purposes,
	 * up to CACHE_MAX images.
	 */
	private int cacheMax = 0;

	private RandomAccessFile raf;

	// maps frame number to timestamp of displayed packet (last packet loaded)
	private Long[] packetTimeStamps;
	// maps frame number to timestamp of key packet (first packet loaded)
	private Long[] keyTimeStamps;
	// array of frame start times in milliseconds

	private IContainer container;
	private IStreamCoder videoDecoder;
	private IVideoResampler resampler;
	private IPacket packet;
	private IVideoPicture picture;
	private double timebase;
	private IConverter converter;

	// all of the following used during loading only
	private ArrayList<Long> packetTSList;
	private ArrayList<Long> keyTSList;
	private ArrayList<Long> packetPtsList; // patched: see exactFrames
	private ArrayList<BufferedImage> imageList;
	private int index = 0;
	private long keyTimeStamp = Long.MIN_VALUE;
	
	// deprecated private int[] frameRefs;

	private int packetCount;

	/**
	 * The firstDisplayPacket is the index of the first displayable video frame.
	 * When the firstDisplayPacket > 0, it means that there are B-Frames(?) that
	 * precede it which must be decoded in order to display the firstDisplayPacket.
	 */
	private int firstDisplayPacket = 0;

	
	/**
	 * true when firstDisplayPacket > 0; indicating that early B(-like?) frames must
	 * be decoded. This seems to disallow key frames. But I can't be sure. Maybe
	 * they just need to be decoded with the key frames themselves. I have not
	 * figured that part out.
	 */
//	private boolean haveBFrames;	

	private int streamIndex = -1;
	private long keyTS0 = Long.MIN_VALUE;
//	private long keyTS1 = Long.MIN_VALUE;

	/**
	 * systemStartPlayTime is the system time when play starts
	 */
	private long systemStartPlayTime;
	/**
	 * frameStartPlayTime is the frame time where play starts
	 */
	private double frameStartPlayTime;
	
	private boolean playSmoothly = false;
	
	
	/**
	 * times from this engine for its reading of the starting times;
	 * distinct from startTimes, which may come from another creator
	 * via a video XMLControlElement
	 */
	protected double[] rawStartTimes;

	/**
	 * 
	 * Currently not called.
	 * 
	 * Gets the number of the last frame before the specified time in milliseconds for the "raw"
	 * start times - the ones for this engine, not the ones from controls.
	 * 
	 * If rawStartTimes is null (always the case in JavaScript), then just use startTimes.
	 * 
	 * It is not clear yet whether 
	 * 
	 * A 0.1-ms slop is added to ensure that double rounding errors are not involved 
	 *
	 * @param time the time in milliseconds
	 * @return the frame number, or -1 if not found
	 */
	protected int getRawFrameNumberBefore(double time) {
		if (rawStartTimes == null)
			return getFrameNumberBefore(time);
		time += TIME_SLOP_MS;
		for (int i = 0; i < rawStartTimes.length; i++) {
			if (time < rawStartTimes[i]) {
				return i - 1;
			}
		}
		return (time < rawDuration * 1000 ? rawStartTimes.length - 1 : -1);
	}


	/**
	 * Initializes this video and loads a video file specified by name
	 *
	 * @param fileName the name of the video file
	 * @param control 
	 * @throws IOException
	 */
	XuggleVideo(String fileName, XMLControl control) throws IOException {
		super(fileName, null, control);
		// create and open a Xuggle container
		// set properties
		OSPLog.finest("Xuggle video loading " + path + " local?: " + isLocal); //$NON-NLS-1$ //$NON-NLS-2$
		if (isExport) {
			// no need to actually load anthing?
			return;
		}
//	    startFailDetection();
//		stopFailDetection();
		//frameRefs = new int[] { -1, -1 };
		frameCount = -1;
		this.control = control;
		String err = openContainer();
		if (err != null) {
			dispose();
			throw new IOException(err);
		}
		packetTSList = new ArrayList<Long>();
		keyTSList = new ArrayList<Long>();
		packetPtsList = new ArrayList<Long>();
		frameTimes = new ArrayList<Double>();
		firePropertyChange(PROPERTY_VIDEO_PROGRESS, fileName, 0);
		firstDisplayPacket = 0;
		if (!VideoIO.loadIncrementally) {
			// NOT just dropping a video
			// step thru container quickly and find all video frames
			while (loadMoreFrames(500)) {
			}
		}

	}

	@Override
	protected void finalizeLoading() throws IOException {
		//stopFailDetection();
		// throw IOException if no frames were loaded
		packetCount = frameCount = packetTSList.size();
		if (packetCount == firstDisplayPacket) {
			firePropertyChange(PROPERTY_VIDEO_PROGRESS, path, null);
			dispose();
			throw new IOException("packets loaded but no complete picture"); //$NON-NLS-1$
		}

		System.out.println(
				"XuggleVideo found " + firstDisplayPacket + " incomplete out of " + packetCount + " total packets");

//		// create imageCache
		if (cacheMax > 0) {
		int nImages = imageList.size();
		imageCache = new BufferedImage[nImages + firstDisplayPacket];
		for (int i = 0, p = firstDisplayPacket; i < nImages; i++)
			imageCache[p++] = imageList.get(i);
			// no longer need imageList
			imageList = null;
		}
		packetTimeStamps = packetTSList.toArray(new Long[packetCount]);
		keyTimeStamps = keyTSList.toArray(new Long[packetCount]);
		setUpExactFrames(); // patched
		// no longer need packetTSList and keyTSList
		packetTSList = null;
		keyTSList = null;
		// set initial video clip properties
		startFrameNumber = 0;
		frameCount = packetCount - firstDisplayPacket;
		endFrameNumber = frameCount - 1;
		// create startTimes array
		rawDuration = container.getDuration()/1e6;
		setStartTimes();
		rawStartTimes = startTimesMS;
		rawFrameCount = frameCount;
		if (control != null) {
			// overwrite startTimes, rawDuration, and frameCount with control's 
			control = setFromControl(control);			
		}
		if (control == null) {
			rawStartTimes = null;
		} else {
			setForControl();
		}

//		if (imageCache.length > firstDisplayPacket)
//			setImage(imageCache[firstDisplayPacket]);

		fullyLoaded = true;
		BufferedImage img = null;
		if (framePts != null && ((img = loadExactPicture(frameCount - 1)) == null || (img = loadExactPicture(0)) == null))
			framePts = null; // patched: not decodable that way, use the stock lookup
		if (img == null) {
			seekToStart();	
			loadPictureFromNextPacket();
			img = getImage(0);
		}
		firePropertyChange(PROPERTY_VIDEO_PROGRESS, path, null);
		if (img == null) {
			dispose();
			throw new IOException("No images"); //$NON-NLS-1$
		}
		setImage(img);
	}

	private void setForControl() {
		rawStartTimes = null;
		// not implemented yet.
	}


	@Override
	public boolean loadMoreFrames(int n) throws IOException {
		if (isFullyLoaded())
			return false;
		//System.out.println("Xuggle.loadMoreFrames");
		int finalIndex = index + n;
		long lastDTS = Long.MIN_VALUE;
		boolean haveImages = false;
		while (index < finalIndex && container.readNextPacket(packet) >= 0) {
			if (VideoIO.isCanceled()) {
				//stopFailDetection();
				firePropertyChange(PROPERTY_VIDEO_PROGRESS, path, null);
				// clean up
				dispose();
				throw new IOException("Canceled by user"); //$NON-NLS-1$
			}
			if (isCurrentStream()) {
				// wouldn't we want to exit the while loop if the stream has changed?
				long dts = packet.getTimeStamp(); // decode time stamp
				if (keyTimeStamp == Long.MIN_VALUE || packet.isKeyPacket()) {
					keyTimeStamp = dts;
				}
				int offset = 0;
				int size = packet.getSize();
//				System.out.println("XV " + imageList.size());
				while (offset < size) {
					// decode the packet into the picture
					int bytesDecoded = videoDecoder.decodeVideo(picture, packet, offset);
					// check for errors
					if (bytesDecoded < 0)
						break;
					offset += bytesDecoded;
					if (!picture.isComplete()) {
						if (!haveImages)
							firstDisplayPacket++;
						else
							System.out.println("!! XuggleVideo picture was incomplete! dts=" + dts + " index=" + index);
						continue;
					}
				}
				if (dts == lastDTS)
					continue;
				lastDTS = dts;
				// save valid buffered images for cache
				boolean isComplete = picture.isComplete();
				if (isComplete)
					haveImages = true;
				if (cacheMax > 0 && isComplete && imageList.size() < cacheMax - firstDisplayPacket) {
					imageList.add(getBufferedImage());
				}

//				dumpImage(containerFrame, getBufferedImage(), "C");				
//				System.out.println(index + " dts=" + dts + " kts=" + keyTimeStamp + " "
//						+ packet.getFormattedTimeStamp() + " " + picture.getFormattedTimeStamp() + " " + picture.isComplete());

				packetTSList.add(dts);
				keyTSList.add(keyTimeStamp);
				packetPtsList.add(packet.getPts());
				if (keyTS0 == Long.MIN_VALUE)
					keyTS0 = dts;
				frameTimes.add((dts - keyTS0) * timebase);
				firePropertyChange(PROPERTY_VIDEO_PROGRESS, path, index++);
				//frameRefs[FRAME] = index++;
			}
		}
		boolean continuing = (index == finalIndex);
		if (!continuing && !isFullyLoaded()) {
			finalizeLoading();
		}
		return continuing;
	}

	void debugCache() {
		if (imageCache != null) {
			for (int i = 0; i < imageCache.length; i++) {
				dumpImage(i, imageCache[i], "img");
			}
		}
	}

	/**
	 * Plays the video at the current rate. Overrides VideoAdapter method.
	 */
	@Override
	public void play() {
		if (getFrameCount() == 1) {
			return;
		}
		int n = getFrameNumber() + 1;
		playing = true;
		firePropertyChange(Video.PROPERTY_VIDEO_PLAYING, null, new Boolean(true));
		startPlayingAtFrame(n);
	}

	/**
	 * Stops the video.
	 */
	@Override
	public void stop() {
		playing = false;
		firePropertyChange(Video.PROPERTY_VIDEO_PLAYING, null, new Boolean(false));
	}

	/**
	 * Sets the frame number. Overrides VideoAdapter setFrameNumber method.
	 *
	 * @param n the desired frame number
	 */
	@Override
	public void setFrameNumber(int n) {
		if (n == frameNumber)
			return;
		long t0 = System.nanoTime();
		super.setFrameNumber(n);
		org.opensourcephysics.cabrillo.tracker.FastPaint.time("XV.super.setFrameNumber", t0);
		t0 = System.nanoTime();
		BufferedImage bi = getImage(n = getFrameNumber());
		org.opensourcephysics.cabrillo.tracker.FastPaint.time("XV.getImage", t0);
		if (bi == null)
			return;
		rawImage = bi;
		t0 = System.nanoTime();
		invalidateVideoAndFilter();
		org.opensourcephysics.cabrillo.tracker.FastPaint.time("XV.invalidateVideoAndFilter", t0);
		t0 = System.nanoTime();
		notifyFrame(n, false);
		org.opensourcephysics.cabrillo.tracker.FastPaint.time("XV.notifyFrame (listeners)", t0);
		if (isPlaying()) {
			SwingUtilities.invokeLater(() -> {
				continuePlaying();
			});
		}
	}

	/**
	 * Sets the relative play rate. Overrides VideoAdapter method.
	 *
	 * @param rate the relative play rate.
	 */
	@Override
	public void setRate(double rate) {
		super.setRate(rate);
		if (isPlaying()) {
			startPlayingAtFrame(getFrameNumber());
		}
	}

	/**
	 * Gets the duration of the media, including a time for the last frame
	 * 
	 * From XuggleVideo code, now also for JSMovieVideo
	 * 
	 * <pre>
	 * 
	 * // ....[0][1][2]...[startFrame][i]...[j][endFrame]...[frameCount-1]
	 * // ....|-----------------duration---------------------------------]
	 * // ....^..^..^..^..^...........^..^..^..^.........^..^ startTimes[i]
	 * // ............................|--| frameDuration[i]
	 * // ..................................................|------------|
	 * // ..................................................frameDuration[frameCoumt-1]
	 * // (note that final frame duration is defined 
	 * // as frameDuration[frameCount-2] here)
	 * 
	 * </pre>
	 *
	 * @return the duration of the media in milliseconds or -1 if no video, or 100
	 *         if one frame
	 */
	@Override
	public double getFrameCountDurationMS() {
		int n = getFrameCount();
		if (n == 1)
			return 100; // arbitrary duration for single-frame video!
		return rawDuration * 1000;
	}

	/**
	 * Sets the playSmoothly flag.
	 * 
	 * @param smooth true to play smoothly
	 */
	@Override
	public void setSmoothPlay(boolean smooth) {
		playSmoothly = smooth;
	}

	/**
	 * Gets the playSmoothly flag.
	 * 
	 * @return true if playing smoothly
	 */
	@Override
	public boolean isSmoothPlay() {
		return playSmoothly;
	}

	/**
	 * Disposes of this video.
	 */
	@Override
	public void dispose() {
		// System.out.println("XuggleVideo.dispose");
		super.dispose();
		disposeXuggle();
	}

	private void disposeXuggle() {
		stopPrefetch();
		if (raf != null) {
			try {
				// System.err.println("XuggleVideo.dispose path =" + path);
				raf.close();
			} catch (IOException e) {
				e.printStackTrace();
			}
			raf = null;
		}

		if (videoDecoder != null) {
			videoDecoder.close();
			videoDecoder.delete();
			videoDecoder = null;
		}
		if (picture != null) {
			picture.delete();
			picture = null;
		}
		if (packet != null) {
			packet.delete();
			packet = null;
		}
		if (container != null) {
			if (container.isOpened())
				container.close();
			container.delete();
			container = null;
		}
		if (newPic != null) {
			newPic.delete();
			newPic = null;
		}
		if (converter != null) {
			converter.delete();
			converter = null;
		}
		if (resampler != null) {
			resampler.delete();
			resampler = null;
		}

		frameTimes = null;

		imageCache = null;

		streamIndex = firstDisplayPacket = -1;
		rawImage = null;
		resampler = null;

		keyTS0 = /* keyTS1 = */ Long.MIN_VALUE;
	}

//______________________________  private methods _________________________

	/**
	 * Sets the system and frame start times.
	 * 
	 * @param frameNumber the frame number at which playing will start
	 */
	private void startPlayingAtFrame(int frameNumber) {
		systemStartPlayTime = System.currentTimeMillis();
		frameStartPlayTime = getFrameTime(frameNumber);
		setFrameNumber(frameNumber);
	}

	/**
	 * Plays the next time-appropriate frame at the current rate.
	 */
	protected void continuePlaying() {
		int n = getFrameNumber();
		int endNo = getEndFrameNumber();
		if (n < endNo) {
			long elapsedTime = System.currentTimeMillis() - systemStartPlayTime;
			double frameTime = frameStartPlayTime + getRate() * elapsedTime;
			int frameToPlay = getFrameNumberBefore(frameTime);
			//System.out.println("xug.contin. "+ n + "/ " + frameToPlay + " /" + endNo);
			while (frameToPlay > -1 && frameToPlay <= n) {
				elapsedTime = System.currentTimeMillis() - systemStartPlayTime;
				frameTime = frameStartPlayTime + getRate() * elapsedTime;
				frameToPlay = getFrameNumberBefore(frameTime);
				//System.out.println("xug.contin. "+ n + "/ " + frameToPlay + " /" + endNo);
			}
			if (frameToPlay == -1) {
				frameToPlay = endNo;
			}
			setFrameNumber(frameToPlay);
		} else if (looping) {
			startPlayingAtFrame(getStartFrameNumber());
		} else {
			stop();
		}
	}


	@SuppressWarnings("deprecation")
	private String openContainer() {
		disposeXuggle();
		container = IContainer.make();
		if (isLocal) {
			try {
				// System.err.println("XV opening " + path);
				raf = new RandomAccessFile(path, "r"); //$NON-NLS-1$

			} catch (FileNotFoundException e) {
			}
		} else {
			raf = null;
			System.out.println("!!XuggleVideo path should be local!" + path);
		}
		if ((raf == null ? container.open(path, IContainer.Type.READ, null)
				: container.open(raf, IContainer.Type.READ, null)) < 0) {
			return "Container could not be opened for " + path;
		}
		if (streamIndex < 0) {
			// find the first video stream in the container
			int nStreams = container.getNumStreams();
			for (int i = 0; i < nStreams; i++) {
				IStream nextStream = container.getStream(i);
				// get the pre-configured decoder that can decode this stream
				IStreamCoder coder = nextStream.getStreamCoder();
				// get the type of stream from the coder's codec type
				if (coder.getCodecType().equals(ICodec.Type.CODEC_TYPE_VIDEO)) {
					streamIndex = i;
					// System.out.println("XuggleVideo Stream index set to " + i);
					videoDecoder = coder;
					timebase = nextStream.getTimeBase().getValue();
					break;
				}
			}
			if (streamIndex < 0) {
				return "no video stream found in " + path;
			}
		} else {
			videoDecoder = container.getStream(streamIndex).getStreamCoder();
			timebase = container.getStream(streamIndex).getTimeBase().getValue();
		}
		if (videoDecoder.open() < 0) {
			// deprecated to open(options,options) but there is no obvious way to 
			// make that the same.
			// https://github.com/artclarke/xuggle-xuggler/blob/master/generated/java/com/xuggle/xuggler/IStreamCoder.java
			return "unable to open video decoder in " + path;
		}
		newPicture();
		packet = IPacket.make();
//		preLoadContainer();
//		seekToStart(); // DB 2/27/22 commented out to fix AVI black images bug
		return null;
	}

	private void newPicture() {
		picture = IVideoPicture.make(videoDecoder.getPixelType(), videoDecoder.getWidth(), videoDecoder.getHeight());
	}

	/**
	 * uses seekKeyFrame: 
	 *  
	 * Seeks to timestamp in the container.
	 * 
	 * Seeking will be done so that the point from which all active streams can be
	 * presented successfully will be closest to targetTimeStamp and within
	 * minTimeStamp/maxTimeStamp.
	 * 
	 * If flags contain SEEK_FLAG_BYTE, then all time stamps are in bytes and are
	 * the file position (this may not be supported by all demuxers). If flags
	 * contain SEEK_FLAG_FRAME, then all time stamps are in frames in the stream
	 * with streamIndex (this may not be supported by all demuxers). Otherwise all
	 * time stamps are in units of the stream selected by stream_index or if
	 * stream_index is -1, in microseconds. If flags contain SEEK_FLAG_ANY, then
	 * non-keyframes are treated as keyframes (this may not be supported by all
	 * demuxers). If flags contain SEEK_FLAG_BACKWARDS, then we will attempt to
	 * search backwards in the container (this may not be supported by all demuxers
	 * and file protocols).
	 * 
	 * This is part of the new seek API which is still under construction. It may
	 * change in future Xuggler versions.
	 * 
	 * Parameters: streamIndex - index of the stream which is used as time base
	 * reference minTimeStamp - smallest acceptable time stamp. targetTimeStamp -
	 * target time stamp. maxTimeStamp - largest acceptable time stamp. flags - A
	 * bitmask of the SEEK_FLAG_* flags, or 0 to turn all flags off. Returns: >=0 on
	 * success, error code otherwise Since: 3.4
	 * 
	 */
	@Override
	protected boolean seekMS(double timeMS) {
		// forward only? "closest"? AFTER or BEFORE?
		long timestamp = timeSecToTimeStamp(timeMS / 1000);
		if (container.seekKeyFrame(streamIndex, Long.MIN_VALUE, timestamp, Long.MAX_VALUE, IContainer.SEEK_FLAG_ANY) < 0)
			return false;		
		return true;
	}

	@Override
	protected BufferedImage getImageForMSTimePoint(double timeMS) {
		seekMS(timeMS);
		if (!loadPictureFromNextPacket()) {
			return null;
		}
		return (picture.isComplete() ? getBufferedImage() : null);
	}

	private long timeSecToTimeStamp(double timeSec) {
		return (long) (timeSec / timebase);
	}

	private boolean seekToStart() {
		// initial time stamps can be negative. See
		// https://opensourcephysics.github.io/resources/CAB/experiments/projectile_model.zip
		return (container.seekKeyFrame(-1, Long.MIN_VALUE, 0, Long.MAX_VALUE,
				IContainer.SEEK_FLAG_BACKWARDS) >= 0);
	}

//	private void preLoadContainer() {
//		int n = 0;
//		int nIncomplete = 0;
//		while (container.readNextPacket(packet) >= 0) {
//			if (isCurrentStream()) {
//				long dts = packet.getTimeStamp();
////				if (keyTS0 == Long.MIN_VALUE)
////					keyTS0 = dts; 
//				int offset = 0;
//				int size = packet.getSize();
//				while (offset < size) {
//					// decode the packet into the picture
//					int bytesDecoded = videoDecoder.decodeVideo(picture, packet, offset);
//					// check for errors
//					if (bytesDecoded < 0)
//						break;
//					offset += bytesDecoded;
//				}
////				System.out.println(n + " : dts="  + packet.getTimeStamp() + " dts="  + packet.getDts() + " "  + packet.getFormattedTimeStamp() + " " + picture.isComplete());
//				if (picture.isComplete()) {
//					if (keyTS1 == Long.MIN_VALUE)
//						keyTS1 = dts; 
//				} else {
////					haveBFrames = true;
//					nIncomplete++;
//				}
//				n++;
//
//			}
//		}
////		if (frameCount < 0)
////			frameCount = n;
//		if (firstDisplayPacket < 0)
//			firstDisplayPacket = nIncomplete;
//	}

	private static String DEBUG_DIR = "c:/temp/tmp/";

	private void dumpImage(int i, BufferedImage bi, String froot) {
		if (DEBUG_DIR == null)
			return;
		try {
			String ii = "00" + i;
			File outputfile = new File(DEBUG_DIR + froot + ii.substring(ii.length() - 2) + ".png");
			ImageIO.write(bi, "png", outputfile);
			System.out.println("XuggleVideo " + outputfile + " created");
		} catch (IOException e) {
		}

	}

	/**
	 * Sets the initial image.
	 *
	 * @param image the image
	 */
	private void setImage(BufferedImage image) {
		rawImage = image;
		size.width = image.getWidth();
		size.height = image.getHeight();
		refreshBufferedImage();
		// create coordinate system and relativeAspects
		coords = new ImageCoordSystem(frameCount);
		coords.addPropertyChangeListener(this);
		aspects = new DoubleArray(frameCount, 1);
	}

//	/**
//	 * Determines if a packet is a key packet.
//	 *
//	 * @param packet the packet
//	 * @return true if packet is a key in the video stream
//	 */
//	private boolean isKeyPacket() {
//		return (isCurrentStream() && packet.isKeyPacket());
//	}

	/**
	 * Determines if a packet is a video packet.
	 *
	 * @param packet the packet
	 * @return true if packet is in the video stream
	 */
	private boolean isCurrentStream() {
		return (packet.getStreamIndex() == streamIndex);
	}

	/**
	 * Loads a picture for a given key timestamp.
	 *
	 * @param keyTS the key timestamp in stream timebase units
	 * @return true if loaded successfully
	 */
	private boolean loadPictureForKeyTimeStamp(long keyTS) {
		long dts = packet.getTimeStamp();
		// if current packet, we are done;
		// positive delta means key is ahead of us
		long delta = keyTS - dts;
		if (delta == 0) {
			return true;
		}
		// if first packet, reset the container
		if (keyTS == keyTimeStamps[0]) {
			resetContainer();
			loadPictureFromNextPacket();
			return true;
		}
		// DB 5-7-2021 changed def of seekTS since for many videos this searches from
		// START
		// when stepping back, making it SUPER slow in long videos
//		long seekTS = (delta < 0 && haveBFrames ? keyTS0 : keyTS);
		long seekTS = keyTS;
		// if delta is negative, seek backwards;
		// if positive and more than a second, seek forward
		boolean doReset = ((delta < 0 || delta > packet.getTimeBase().getDenominator()) && container
				.seekKeyFrame(streamIndex, seekTS, seekTS, seekTS, delta < 0 ? IContainer.SEEK_FLAG_BACKWARDS : 0) < 0);
		// allow for a second pass with a container reset between two passes, or, if not
		// found here, a reset first and only one pass
		if (doReset)
			resetContainer();
		while (container.readNextPacket(packet) >= 0) {
			dts = packet.getTimeStamp();
			if (dts == keyTS && (packet.getStreamIndex() == streamIndex)) {
				loadPictureFromPacket();
				return true;
			}
			if (firstDisplayPacket > 0 && dts < keyTS) {
				loadPictureFromPacket();
			}
// shouldn't be possible
//			if (isCurrentStream() && dts > keyTS) {
//				// unlikely to go this far. 
//				if (nPasses++ > 1)
//					break;
//				resetContainer();
//			}
		}
		// unlikely to be possible
		return false;
	}

	/**
	 * Resets the container to the beginning.
	 */
	private void resetContainer() {
		// seek backwards--this will fail for streamed web videos
		// System.out.println("resetting container");
		if (!seekToStart()) {
			openContainer();
		}
	}

	/**
	 * Loads the Xuggle picture with all data needed to display a specified frame.
	 *
	 * @param frameNumber the Tracker frame number
	 * @return true if loaded successfully
	 */
	private BufferedImage loadPictureForFrame(int frameNumber) {
		int index = frameNumberToContainerIndex(frameNumber);
		long targetTS = packetTimeStamps[index];
		// check to see if seek is needed
		long currentTS = packet.getTimeStamp();
		long keyTS = keyTimeStamps[index];
		boolean justLoadNext = (currentTS >= keyTS && currentTS < targetTS);
		if (currentTS != targetTS || !isCurrentStream()) {
			// frame is not already loaded
			if (justLoadNext ? loadPictureFromNextPacket() : loadPictureForKeyTimeStamp(keyTS)) {
				// scan to appropriate packet
				while (isCurrentStream() && (currentTS = packet.getTimeStamp()) != targetTS) {
					loadPictureFromNextPacket();
				}
			}
		}
//		System.out.println("XuggleVideo.loadPicture " + picture.isComplete() + " index=" + index + " cts=" + currentTS
//				+ " firstDisplay=" + firstDisplayPacket + " codec=" + videoDecoder.getCodecID());
		return (picture.isComplete() ? getBufferedImage() : null);
	}

	// ---------------------------------------------------------------- patched: exact frames

	/**
	 * Stock Tracker numbers frames by packet (decode order) and shows whatever
	 * picture the decoder returns with that packet. In videos with reordered
	 * pictures (H.264 / HEVC B-frames, as phones record) the decoder returns
	 * pictures some frames late, so the image shown is not the frame asked for,
	 * and jumping to a frame near a key frame shows a picture left over from before
	 * the jump. For such videos frame n is found here by time stamp instead: the
	 * n-th picture in display order. Null for other videos (stock lookup).
	 * Off with -Dtracker.xuggle.exact=false.
	 */
	private long[] framePts; // display times of the frames, microseconds, ascending
	private long[] keyPts, keyDts; // key packets: display time (microseconds), decode time stamp
	private int exactIndex = -1; // frame now in picture, -1 if none
	private boolean exactDrained; // decoder has been flushed at the end of the file

	private void setUpExactFrames() {
		ArrayList<Long> pts = packetPtsList;
		packetPtsList = null;
		if ("false".equalsIgnoreCase(System.getProperty("tracker.xuggle.exact")) || cacheMax > 0 || pts == null //$NON-NLS-1$ //$NON-NLS-2$
				|| pts.size() != packetCount)
			return;
		boolean reordered = false;
		long[] us = new long[packetCount];
		ArrayList<Integer> keys = new ArrayList<>();
		for (int i = 0; i < packetCount; i++) {
			long t = pts.get(i);
			if (t == Long.MIN_VALUE)
				return; // no display time stamps
			us[i] = Math.round(t * timebase * 1e6);
			reordered |= i > 0 && us[i] < us[i - 1];
			if (keyTimeStamps[i].equals(packetTimeStamps[i]))
				keys.add(i);
		}
		if (!reordered)
			return;
		long[] sorted = us.clone();
		java.util.Arrays.sort(sorted);
		for (int i = 1; i < packetCount; i++)
			if (sorted[i] == sorted[i - 1])
				return; // ambiguous
		keyPts = new long[keys.size()];
		keyDts = new long[keys.size()];
		for (int k = 0; k < keyPts.length; k++) {
			keyPts[k] = us[keys.get(k)];
			keyDts[k] = packetTimeStamps[keys.get(k)];
		}
		framePts = sorted;
		firstDisplayPacket = 0;
		// frame times are display times, in seconds
		frameTimes.clear();
		for (long t : sorted)
			frameTimes.add((t - sorted[0]) / 1e6);
	}

	/** the frame whose display time is nearest to us */
	private int exactFrameAt(long us) {
		int i = java.util.Arrays.binarySearch(framePts, us);
		if (i >= 0)
			return i;
		i = -i - 1;
		if (i == framePts.length || i > 0 && us - framePts[i - 1] < framePts[i] - us)
			i--;
		return i;
	}

	/** Decodes frame n, on from the current picture when possible, else from the key frame before it. */
	private BufferedImage loadExactPicture(int n) {
		if (exactIndex == n && picture.isComplete())
			return getBufferedImage();
		int k = keyPts.length - 1;
		while (k > 0 && keyPts[k] > framePts[n])
			k--;
		boolean onward = exactIndex >= 0 && exactIndex < n && !exactDrained && packet.getTimeStamp() >= keyDts[k];
		if (!onward) {
			exactIndex = -1;
			// a fresh decoder: a seek alone leaves pictures from before it in the old one
			videoDecoder.close();
			videoDecoder.delete();
			videoDecoder = container.getStream(streamIndex).getStreamCoder();
			if (videoDecoder.open() < 0)
				return null;
			exactDrained = false;
			if (k == 0 || container.seekKeyFrame(streamIndex, keyDts[k], keyDts[k], keyDts[k],
					IContainer.SEEK_FLAG_BACKWARDS) < 0)
				seekToStart();
		}
		while (true) {
			boolean eof = exactDrained;
			while (!eof) {
				eof = container.readNextPacket(packet) < 0;
				if (eof || isCurrentStream())
					break;
			}
			if (eof && !exactDrained) {
				// empty packets fetch the pictures still held by the decoder
				packet.delete();
				packet = IPacket.make();
				exactDrained = true;
			}
			int offset = 0, size = packet.getSize();
			boolean any = false;
			do {
				int bytes = videoDecoder.decodeVideo(picture, packet, offset);
				if (bytes < 0)
					break;
				offset += bytes;
				if (picture.isComplete()) {
					any = true;
					exactIndex = exactFrameAt(picture.getTimeStamp());
					if (exactIndex >= n)
						return getBufferedImage(); // n, or the next one there is if n is damaged
				}
			} while (offset < size);
			if (eof && !any)
				return null;
		}
	}

	private int frameNumberToContainerIndex(int n) {
		return (n + firstDisplayPacket) % packetCount;
	}

//	/**
//	 * Gets the frame number for a specified timestamp.
//	 *
//	 * @param timeStamp the timestamp in stream timebase units
//	 * @return the frame number, or -1 if not found
//	 */
//	private int getContainerFrame(long timeStamp) {
//		for (int i = 0; i < frameCount; i++) {
//			if (packetTimeStamps[i] == timeStamp)
//				return i;
//		}
//		return -1;
//	}

	/**
	 * Gets the BufferedImage for a specified Tracker video frame.
	 *
	 * @param frameNumber the Tracker frame number (zero-based)
	 * @return the image, or null if failed to load
	 */
	private BufferedImage getImage(int frameNumber) {
		if (frameNumber < 0 || frameNumber >= frameCount)
			return null;
		int index = frameNumberToContainerIndex(frameNumber);
		BufferedImage bi = (imageCache != null && index < imageCache.length ? imageCache[index] : null);
		if (bi != null)
			return bi;
		// patched: frames stepped through in order come from a decoder running ahead
		if (prefetcher != null && !org.opensourcephysics.media.core.Patch.ON)
			stopPrefetch(); // stock behaviour while Fast is off
		if (prefetcher != null) {
			bi = prefetcher.take(frameNumber);
			if (bi != null) {
				prefetched.put(bi, Boolean.TRUE);
				lastRequested = frameNumber;
				return bi;
			}
			stopPrefetch();
		}
		bi = framePts != null ? loadExactPicture(frameNumber) : loadPictureForFrame(frameNumber);
		boolean sequential = (frameNumber == lastRequested + 1);
		lastRequested = frameNumber;
		if (PREFETCH && org.opensourcephysics.media.core.Patch.ON && sequential && bi != null && fullyLoaded && picture.isComplete()
				&& frameNumber + 1 < frameCount && prefetchFailures < 3)
			startPrefetch(frameNumber, bi);
		return bi;
	}

	// ---------------------------------------------------------------- patched: prefetch

	/** -Dtracker.xuggle.prefetch=false turns read-ahead decoding off. */
	static final boolean PREFETCH = !"false".equalsIgnoreCase(System.getProperty("tracker.xuggle.prefetch"));
	/** Frames decoded ahead at most. */
	private static final int PREFETCH_DEPTH = 8;

	private Prefetcher prefetcher;
	private int lastRequested = Integer.MIN_VALUE;
	private int prefetchFailures;

	/**
	 * Starts decoding the frames after frameNumber on a background thread, from
	 * the key frame before the one Tracker itself would seek to. Frame images are
	 * identified by presentation time stamp, counting on from the picture Tracker
	 * just decoded for frameNumber, and nothing is delivered unless the
	 * prefetcher's own picture for frameNumber is byte-identical to Tracker's.
	 */
	private void startPrefetch(int frameNumber, BufferedImage current) {
		stopPrefetch();
		int index = frameNumberToContainerIndex(frameNumber);
		long key = keyTimeStamps[index];
		// one key frame further back, so pictures referring across the key decode right
		long seekKey = key;
		for (int i = index; --i >= 0;) {
			if (keyTimeStamps[i] < key) {
				seekKey = keyTimeStamps[i];
				break;
			}
		}
		prefetcher = new Prefetcher(path, isLocal, streamIndex,
				seekKey == keyTimeStamps[0] ? Long.MIN_VALUE : seekKey, picture.getTimeStamp(), current,
				frameNumber + 1, frameCount - 1);
		prefetcher.start();
	}

	/** true while bufferedImage is a prefetched frame image itself rather than VideoAdapter's own buffer */
	private boolean bufferBorrowed;

	/**
	 * Patched: VideoAdapter copies every raw frame into its INT_RGB buffer (8 MB per
	 * HD frame, ~2 ms). Prefetched frames already are INT_RGB images of the video
	 * size, made the same way, so the buffer simply becomes that image: identical
	 * pixels, no copy. Frames from the normal path still get the copy, into a
	 * fresh buffer so a previous frame's image is never drawn over.
	 */
	@Override
	protected void updateBufferedImage() {
		if (!isValidImage && rawImage instanceof BufferedImage) {
			BufferedImage raw = (BufferedImage) rawImage;
			if (prefetchedImage(raw) && raw.getWidth() == size.width && raw.getHeight() == size.height) {
				bufferedImage = raw;
				bufferBorrowed = true;
				isValidImage = true;
				return;
			}
		}
		if (bufferBorrowed && !isValidImage) {
			bufferedImage = null;
			bufferBorrowed = false;
		}
		super.updateBufferedImage();
	}

	/** images handed out by a prefetcher; weak, so frames already let go are not kept */
	private final java.util.Map<BufferedImage, Boolean> prefetched = java.util.Collections
			.synchronizedMap(new java.util.WeakHashMap<>());

	private boolean prefetchedImage(BufferedImage bi) {
		return bi.getType() == BufferedImage.TYPE_INT_RGB && prefetched.containsKey(bi);
	}

	/**
	 * The image of a coming frame if the read-ahead decoder already has it, else
	 * null. Does not wait and does not consume the image.
	 *
	 * @param frameNumber the frame number
	 * @return the image or null
	 */
	public BufferedImage peekPrefetched(int frameNumber) {
		Prefetcher p = prefetcher;
		return p == null ? null : p.peek(frameNumber);
	}

	private void stopPrefetch() {
		if (prefetcher != null) {
			if (prefetcher.failed)
				prefetchFailures++;
			prefetcher.cancel();
			prefetcher = null;
		}
	}

	private static final class Prefetcher extends Thread {
		private final String path;
		private final boolean local;
		private final int stream;
		private final long seekTS;
		private final long ptsCurrent;
		private BufferedImage current;
		private final int last;
		private final java.util.ArrayDeque<BufferedImage> queue = new java.util.ArrayDeque<>();
		/** frame number of the queue head, or of the next frame decoded when empty */
		private int head;
		private volatile boolean cancelled;
		volatile boolean failed;
		private boolean done;

		Prefetcher(String path, boolean local, int stream, long seekTS, long ptsCurrent, BufferedImage current,
				int first, int last) {
			super("Xuggle prefetch"); //$NON-NLS-1$
			setDaemon(true);
			this.path = path;
			this.local = local;
			this.stream = stream;
			this.seekTS = seekTS;
			this.ptsCurrent = ptsCurrent;
			this.current = current;
			this.head = first;
			this.last = last;
		}

		void cancel() {
			cancelled = true;
			synchronized (this) {
				queue.clear();
				notifyAll();
			}
		}

		/**
		 * The image of frame n if this prefetcher is running toward it, or null when n
		 * is behind it, too far ahead, or the prefetcher failed or ended.
		 */
		synchronized BufferedImage take(int n) {
			if (failed || n < head || n > head + queue.size() + 2 * PREFETCH_DEPTH)
				return null;
			long deadline = System.currentTimeMillis() + 5000;
			while (true) {
				while (!queue.isEmpty() && head < n) {
					queue.poll();
					head++;
					notifyAll();
				}
				if (!queue.isEmpty() && head == n) {
					BufferedImage bi = queue.poll();
					head++;
					notifyAll();
					return bi;
				}
				long wait = deadline - System.currentTimeMillis();
				if (failed || done || cancelled || wait <= 0)
					return null;
				try {
					wait(wait);
				} catch (InterruptedException e) {
					return null;
				}
			}
		}

		/** the queued image of frame n, or null */
		synchronized BufferedImage peek(int n) {
			if (failed || n < head || n >= head + queue.size())
				return null;
			int i = head;
			for (BufferedImage bi : queue) {
				if (i++ == n)
					return bi;
			}
			return null;
		}

		private synchronized void put(BufferedImage bi) throws InterruptedException {
			while (queue.size() >= PREFETCH_DEPTH && !cancelled)
				wait();
			if (cancelled)
				throw new InterruptedException();
			queue.add(bi);
			notifyAll();
		}

		/** frame number the next decoded image will have */
		private synchronized int nextFrame() {
			return head + queue.size();
		}

		@Override
		public void run() {
			IContainer c = null;
			IStreamCoder dec = null;
			RandomAccessFile file = null;
			try {
				c = IContainer.make();
				if (local)
					file = new RandomAccessFile(path, "r"); //$NON-NLS-1$
				if ((file == null ? c.open(path, IContainer.Type.READ, null)
						: c.open(file, IContainer.Type.READ, null)) < 0)
					throw new IOException("open"); //$NON-NLS-1$
				dec = c.getStream(stream).getStreamCoder();
				// frame threads keep several pictures in flight; output is identical to one thread
				int threads = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors() / 2));
				dec.setProperty("threads", String.valueOf(threads)); //$NON-NLS-1$
				if (dec.open() < 0)
					throw new IOException("decoder"); //$NON-NLS-1$
				if (seekTS != Long.MIN_VALUE)
					c.seekKeyFrame(stream, seekTS, seekTS, seekTS, IContainer.SEEK_FLAG_BACKWARDS);
				else
					c.seekKeyFrame(-1, Long.MIN_VALUE, 0, Long.MAX_VALUE, IContainer.SEEK_FLAG_BACKWARDS);
				IVideoPicture pic = IVideoPicture.make(dec.getPixelType(), dec.getWidth(), dec.getHeight());
				Images images = new Images();
				IPacket pk = IPacket.make();
				boolean verified = false;
				try {
					while (!cancelled && nextFrame() <= last) {
						boolean eof = c.readNextPacket(pk) < 0;
						if (eof) {
							// flush the pictures still held by the frame threads
							pk.delete();
							pk = IPacket.make();
						} else if (pk.getStreamIndex() != stream) {
							continue;
						}
						int off = 0, size = pk.getSize();
						boolean any = false;
						do {
							int n = dec.decodeVideo(pic, pk, off);
							if (n < 0)
								break;
							off += n;
							if (!pic.isComplete())
								continue;
							any = true;
							long pts = pic.getTimeStamp();
							if (!verified) {
								if (pts < ptsCurrent)
									continue;
								if (pts > ptsCurrent || !sameImage(images.get(pic), current))
									throw new IllegalStateException("prefetch out of step with the video"); //$NON-NLS-1$
								verified = true;
								current = null;
								continue;
							}
							if (pts <= ptsCurrent)
								throw new IllegalStateException("time stamps out of order"); //$NON-NLS-1$
							put(images.getIntRgb(pic));
							if (nextFrame() > last)
								break;
						} while (off < size && !cancelled);
						if (eof && !any)
							break;
					}
				} finally {
					images.delete();
					pk.delete();
					pic.delete();
				}
			} catch (InterruptedException e) {
				// cancelled
			} catch (Throwable e) {
				if (!cancelled) {
					failed = true;
					OSPLog.warning("Xuggle prefetch stopped: " + e); //$NON-NLS-1$
				}
			} finally {
				if (dec != null) {
					dec.close();
					dec.delete();
				}
				if (c != null) {
					if (c.isOpened())
						c.close();
					c.delete();
				}
				if (file != null) {
					try {
						file.close();
					} catch (IOException e) {
					}
				}
				synchronized (this) {
					done = true;
					notifyAll();
				}
			}
		}

		/**
		 * The image as TYPE_INT_RGB, drawn the way VideoAdapter draws every raw frame
		 * into its INT_RGB buffer, in horizontal strips on several threads. The event
		 * thread's own copy into that buffer is then a plain INT_RGB blit instead of
		 * a per-pixel BGR conversion of the whole frame.
		 */
		private static BufferedImage toIntRgb(BufferedImage src) {
			int w = src.getWidth(), h = src.getHeight();
			BufferedImage dst = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
			int strips = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 4));
			java.util.stream.IntStream.range(0, strips).parallel().forEach(i -> {
				int y0 = h * i / strips, y1 = h * (i + 1) / strips;
				java.awt.Graphics2D g = dst.createGraphics();
				g.setClip(0, y0, w, y1 - y0);
				g.drawImage(src, 0, 0, null);
				g.dispose();
			});
			return dst;
		}

		private static boolean sameImage(BufferedImage a, BufferedImage b) {
			if (a == null || b == null || a.getWidth() != b.getWidth() || a.getHeight() != b.getHeight()
					|| a.getType() != b.getType())
				return false;
			java.awt.image.DataBuffer da = a.getRaster().getDataBuffer(), db = b.getRaster().getDataBuffer();
			if (da instanceof java.awt.image.DataBufferByte && db instanceof java.awt.image.DataBufferByte)
				return java.util.Arrays.equals(((java.awt.image.DataBufferByte) da).getData(),
						((java.awt.image.DataBufferByte) db).getData());
			if (da instanceof java.awt.image.DataBufferInt && db instanceof java.awt.image.DataBufferInt)
				return java.util.Arrays.equals(((java.awt.image.DataBufferInt) da).getData(),
						((java.awt.image.DataBufferInt) db).getData());
			return false;
		}
	}

	/** Picture to BufferedImage the same way as getBufferedImage(). */
	private static final class Images {
		private IVideoResampler resampler;
		private IVideoPicture out;
		private IConverter converter;

		/**
		 * The picture as TYPE_INT_RGB straight from the BGR24 bytes: the same pixels
		 * as get() drawn into an INT_RGB image (Java2D stores 0x00RRGGBB), without
		 * the intermediate 3-byte image and the draw. Rows in parallel strips.
		 */
		BufferedImage getIntRgb(IVideoPicture picture) {
			IVideoPicture src = bgr(picture);
			int w = src.getWidth(), h = src.getHeight();
			java.util.concurrent.atomic.AtomicReference<com.xuggle.ferry.JNIReference> ref = new java.util.concurrent.atomic.AtomicReference<>();
			try {
				java.nio.ByteBuffer bb = src.getByteBuffer(ref);
				if (bb == null || bb.capacity() < w * h * 3)
					return Prefetcher.toIntRgb(get(picture));
				BufferedImage dst = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
				int[] px = ((java.awt.image.DataBufferInt) dst.getRaster().getDataBuffer()).getData();
				int strips = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 4));
				java.util.stream.IntStream.range(0, strips).parallel().forEach(i -> {
					int y0 = h * i / strips, y1 = h * (i + 1) / strips;
					byte[] row = new byte[w * 3];
					for (int y = y0; y < y1; y++) {
						bb.get(y * w * 3, row, 0, row.length);
						for (int x = 0, o = 0, k = y * w; x < w; x++, o += 3, k++)
							px[k] = ((row[o + 2] & 0xff) << 16) | ((row[o + 1] & 0xff) << 8) | (row[o] & 0xff);
					}
				});
				return dst;
			} finally {
				if (ref.get() != null)
					ref.get().delete();
			}
		}

		/** the picture in BGR24, resampled if needed */
		private IVideoPicture bgr(IVideoPicture picture) {
			if (picture.getPixelType() == IPixelFormat.Type.BGR24)
				return picture;
			if (resampler == null) {
				resampler = IVideoResampler.make(picture.getWidth(), picture.getHeight(), IPixelFormat.Type.BGR24,
						picture.getWidth(), picture.getHeight(), picture.getPixelType());
				if (resampler == null)
					throw new IllegalStateException("resampler"); //$NON-NLS-1$
				out = IVideoPicture.make(resampler.getOutputPixelFormat(), picture.getWidth(), picture.getHeight());
			}
			if (resampler.resample(out, picture) < 0 || out.getPixelType() != IPixelFormat.Type.BGR24)
				throw new IllegalStateException("resample"); //$NON-NLS-1$
			return out;
		}

		BufferedImage get(IVideoPicture picture) {
			IVideoPicture src = picture;
			if (picture.getPixelType() != IPixelFormat.Type.BGR24) {
				if (resampler == null) {
					resampler = IVideoResampler.make(picture.getWidth(), picture.getHeight(), IPixelFormat.Type.BGR24,
							picture.getWidth(), picture.getHeight(), picture.getPixelType());
					if (resampler == null)
						throw new IllegalStateException("resampler"); //$NON-NLS-1$
					out = IVideoPicture.make(resampler.getOutputPixelFormat(), picture.getWidth(), picture.getHeight());
				}
				if (resampler.resample(out, picture) < 0 || out.getPixelType() != IPixelFormat.Type.BGR24)
					throw new IllegalStateException("resample"); //$NON-NLS-1$
				src = out;
			}
			if (converter == null)
				converter = ConverterFactory.createConverter(
						ConverterFactory.findRegisteredConverter(ConverterFactory.XUGGLER_BGR_24).getDescriptor(), src);
			return converter.toImage(src);
		}

		void delete() {
			if (converter != null)
				converter.delete();
			if (out != null)
				out.delete();
			if (resampler != null)
				resampler.delete();
		}
	}

	IVideoPicture newPic;

	private boolean fullyLoaded;

	/**
	 * Gets the BufferedImage for the current Xuggle picture.
	 *
	 * @return the image, or null if unable to resample
	 */
	private BufferedImage getBufferedImage() {
		// if needed, convert picture into BGR24 format
		if (picture.getPixelType() == IPixelFormat.Type.BGR24) {
			newPic = picture;
		} else {
			if (resampler == null) {
				resampler = IVideoResampler.make(picture.getWidth(), picture.getHeight(), IPixelFormat.Type.BGR24,
						picture.getWidth(), picture.getHeight(), picture.getPixelType());
				if (resampler == null) {
					OSPLog.warning("Could not create color space resampler"); //$NON-NLS-1$
					return null;
				}
				newPic = IVideoPicture.make(resampler.getOutputPixelFormat(), picture.getWidth(), picture.getHeight());
			}
			if (resampler.resample(newPic, picture) < 0 || newPic.getPixelType() != IPixelFormat.Type.BGR24) {
				OSPLog.warning("Could not encode video as BGR24"); //$NON-NLS-1$
				return null;
			}
		}

		// use IConverter to convert picture to buffered image
		if (converter == null) {
			converter = ConverterFactory.createConverter(
					ConverterFactory.findRegisteredConverter(ConverterFactory.XUGGLER_BGR_24).getDescriptor(), newPic);
		}
		BufferedImage image = converter.toImage(newPic);
		// garbage collect to play smoothly--but slows down playback speed
		// significantly!
		if (playSmoothly)
			System.gc();
		return image;
	}

	/**
	 * Loads the next video packet in the container into the current Xuggle picture.
	 *
	 * @return true if successfully loaded
	 */
	private boolean loadPictureFromNextPacket() {
		while (container.readNextPacket(packet) >= 0) {
			if (isCurrentStream()) {
				return loadPictureFromPacket();
			}
			// should never get here
		}
		return false;
	}

	/**
	 * Loads the current video packet into the IPicture object.
	 *
	 * @param packet the packet
	 * @return true if successfully loaded
	 */
	private boolean loadPictureFromPacket() {
		int offset = 0;
		int size = packet.getSize();
		while (offset < size) {
			// decode the packet into the picture
			int bytesDecoded = videoDecoder.decodeVideo(picture, packet, offset);

			// check for errors
			if (bytesDecoded < 0)
				return false;

			offset += bytesDecoded;
			if (picture.isComplete()) {
				break;
			}
		}
//		System.out.println("loadPictureFromPacket " + picture.isComplete() + " " + packet.getFormattedTimeStamp() 
//		+ " " + packet.getTimeStamp() + " " + picture.getFormattedTimeStamp());
		return true;
	}

	@Override
	public String getTypeName() {
		return MovieFactory.ENGINE_XUGGLE;
	}

	@Override
	public int getLoadedFrameCount() {
		return index;
	}

	@Override
	public boolean isFullyLoaded() {
		return fullyLoaded;
	}

	@Override
	public int getLoadableFrameCount() {
		return endFrameNumber + 1;
	}

	@Override
	public void setLoadableFrameCount(int n) {
		endFrameNumber = n - 1;
	}

	/**
	 * Returns an XML.ObjectLoader to save and load XuggleVideo data.
	 *
	 * @return the object loader
	 */
	public static XML.ObjectLoader getLoader() {
		return new Loader();
	}

	/**
	 * A class to save and load XuggleVideo data.
	 */
	static public class Loader extends MovieVideo.Loader {

		@Override
		protected VideoAdapter createVideo(XMLControl control, String path) throws IOException {
			XuggleVideo video = new XuggleVideo(path, control);
			setVideo(path, video, MovieFactory.ENGINE_XUGGLE);
			return video;
		}
	}

	@Override
	protected String getPlatform() {
		return PLATFORM_JAVA;
	}


}
