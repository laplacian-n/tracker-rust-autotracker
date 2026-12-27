package org.opensourcephysics.cabrillo.tracker;

import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.FlowLayout;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.WeakHashMap;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JSpinner;
import javax.swing.SpinnerNumberModel;
import javax.swing.Timer;

import org.opensourcephysics.controls.XMLControl;
import org.opensourcephysics.controls.XMLControlElement;
import org.opensourcephysics.display.Drawable;
import org.opensourcephysics.display.DrawingPanel;
import org.opensourcephysics.media.core.EdgeTracker;
import org.opensourcephysics.media.core.ImageCoordSystem;
import org.opensourcephysics.media.core.TPoint;
import org.opensourcephysics.media.core.Trackable;
import org.opensourcephysics.media.core.Video;
import org.opensourcephysics.media.core.VideoClip;
import org.opensourcephysics.media.core.VideoPlayer;

/**
 * patched (new): Track > Track Edge...
 *
 * Follows a straight edge that turns about a pivot. The user lays a tape measure
 * along it (first end on the pivot, second on the far end); from the current
 * frame on, {@link EdgeTracker} finds the edge on every frame, the tape is moved
 * onto it and, if wanted, the far end is marked as a point mass. With the axes'
 * origin at the pivot the point mass then has the edge's angle and angular
 * velocity as its own data.
 */
final class EdgeTracking {

	private static final Map<TrackerPanel, EdgeTracking> OPEN = new WeakHashMap<>();
	private static final int GIVE_UP = 4; // frames in a row without the edge

	final TrackerPanel panel;
	final JDialog dialog;
	final JSpinner turn = new JSpinner(new SpinnerNumberModel(10, 1, 45, 1));
	final JComboBox<String> look = new JComboBox<>(
			new String[] { "Find out from the first frame", "Dark line", "Bright line", "Border between two shades" });
	final JCheckBox markTip = new JCheckBox("Mark the far end as a point mass", true);
	final JCheckBox moveOrigin = new JCheckBox("Put the axes' origin at the pivot (gives \u03b8 and \u03c9)", true);
	final JButton track = new JButton("Track"), swap = new JButton("Swap Ends"), copy = new JButton("Copy Table"),
			close = new JButton("Close");
	final JLabel status = new JLabel(" ");

	TapeMeasure tape;
	PointMass tip;
	/** frame -> {angle in world coordinates (degrees, continuous), its error (degrees)} */
	final TreeMap<Integer, double[]> angles = new TreeMap<>();
	private Timer timer;
	private EdgeTracker tracker;
	private int step, lastFound;
	private XMLControl tapeBefore, tipBefore, coordsBefore;
	private boolean warnSkipped;

	/** rings the pivot end of the tape (Trackable: a VideoPanel cannot hold other drawables in image space) */
	private static abstract class Mark implements Drawable, Trackable {
	}

	private final Mark pivotMark = new Mark() {
		@Override
		public void draw(DrawingPanel p, Graphics g) {
			TapeStep s = tapeStep();
			if (s == null || !tape.isVisible())
				return;
			int x = p.xToPix(s.getEnd1().getX()), y = p.yToPix(s.getEnd1().getY());
			Graphics2D g2 = (Graphics2D) g.create();
			g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			g2.setStroke(new BasicStroke(2));
			g2.setColor(tape.getColor());
			g2.drawOval(x - 10, y - 10, 20, 20);
			g2.drawString("pivot", x + 13, y + 5);
			if (timer == null && !angles.isEmpty() && !angles.containsKey(panel.getFrameNumber())) {
				// the tape cannot be left out on single frames: say that it shows an older angle
				int u = p.xToPix(s.getEnd2().getX()), v = p.yToPix(s.getEnd2().getY());
				g2.drawString("not tracked on this frame", (x + u) / 2 + 8, (y + v) / 2 + 24);
			}
			g2.dispose();
		}
	};

	static void show(TrackerPanel panel) {
		TFrame frame = panel.getTFrame();
		if (panel.getVideo() == null) {
			JOptionPane.showMessageDialog(frame, "Open a video first.", "Track Edge", JOptionPane.INFORMATION_MESSAGE);
			return;
		}
		EdgeTracking e = OPEN.get(panel);
		if (e == null)
			OPEN.put(panel, e = new EdgeTracking(panel));
		if (!e.dialog.isVisible()) {
			e.start();
			e.dialog.setLocationRelativeTo(frame);
			e.dialog.setLocation(frame.getX() + frame.getWidth() - e.dialog.getWidth() - 40, frame.getY() + 120);
		}
		e.dialog.setVisible(true);
	}

	EdgeTracking(TrackerPanel panel) {
		this.panel = panel;
		dialog = new JDialog(panel.getTFrame(), "Track Edge", false);
		dialog.setContentPane(content());
		dialog.getRootPane().setDefaultButton(track);
		dialog.pack();
		dialog.setResizable(false);
		dialog.setDefaultCloseOperation(JDialog.HIDE_ON_CLOSE);
		dialog.addWindowListener(new WindowAdapter() {
			@Override
			public void windowClosing(WindowEvent e) {
				finish();
			}
		});
		track.addActionListener((e) -> {
			if (timer != null)
				stop("Stopped.");
			else
				run();
		});
		swap.addActionListener((e) -> swapEnds());
		copy.addActionListener((e) -> Toolkit.getDefaultToolkit().getSystemClipboard()
				.setContents(new StringSelection(table()), null));
		close.addActionListener((e) -> {
			finish();
			dialog.setVisible(false);
		});
		copy.setEnabled(false);
	}

	private JPanel content() {
		JPanel p = new JPanel(new BorderLayout(0, 10));
		p.setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));
		p.add(new JLabel("<html><body style='width:300px'>1. Go to the first frame to track.<br>"
				+ "2. Drag the tape's ends onto the edge: the ringed end on the <b>pivot</b>, the other on the far end.<br>"
				+ "3. Press Track.</body></html>"), BorderLayout.NORTH);
		JPanel form = new JPanel(new GridBagLayout());
		GridBagConstraints c = new GridBagConstraints();
		c.anchor = GridBagConstraints.WEST;
		c.insets = new Insets(2, 0, 2, 8);
		c.gridy = 0;
		form.add(new JLabel("The edge is a"), c);
		form.add(look, c);
		c.gridy++;
		form.add(new JLabel("Turns at most"), c);
		JPanel t = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
		t.add(turn);
		t.add(new JLabel(" degrees per frame"));
		form.add(t, c);
		c.gridwidth = 2;
		c.gridy++;
		form.add(markTip, c);
		c.gridy++;
		form.add(moveOrigin, c);
		p.add(form, BorderLayout.CENTER);
		JPanel south = new JPanel(new BorderLayout(0, 8));
		south.add(status, BorderLayout.NORTH);
		JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
		buttons.add(swap);
		buttons.add(copy);
		buttons.add(track);
		buttons.add(close);
		south.add(buttons, BorderLayout.SOUTH);
		p.add(south, BorderLayout.SOUTH);
		return p;
	}

	/** Uses the selected tape measure, or lays a new one across the middle of the view. */
	void start() {
		TTrack selected = panel.getSelectedTrack();
		if (tape == null || !panel.getTracks().contains(tape)) {
			tape = null;
			tip = null;
			angles.clear();
			copy.setEnabled(false);
		}
		if (selected instanceof TapeMeasure && ((TapeMeasure) selected).isReadOnly() && selected != tape) {
			tape = (TapeMeasure) selected;
			tip = null;
			angles.clear();
		}
		if (tape == null) {
			tape = new TapeMeasure();
			tape.setReadOnly(true); // measures only: does not touch the calibration
			double x = panel.getVideo().getImage().getWidth() / 2.0, y = panel.getVideo().getImage().getHeight() / 2.0;
			MainTView view = panel.getTFrame().getMainView(panel);
			if (view != null && view.scrollPane.getViewport().getWidth() > 0) {
				Rectangle r = view.scrollPane.getViewport().getViewRect();
				x = panel.pixToX(r.x + r.width / 2);
				y = panel.pixToY(r.y + r.height / 2);
			}
			tape.createStep(0, x - 80, y + 60, x + 80, y - 60);
			tape.setDefaultNameAndColor(panel, " "); //$NON-NLS-1$
			panel.addTrack(tape);
			tape.setName(freeName("edge"));
		}
		panel.setSelectedPoint(null);
		panel.setSelectedTrack(tape);
		panel.removeDrawable(pivotMark);
		panel.addDrawable(pivotMark);
		boolean own = !panel.getCoords().isLocked() && !(panel.getCoords() instanceof ReferenceFrame);
		moveOrigin.setEnabled(own);
		if (!own)
			moveOrigin.setSelected(false);
		status.setText(" ");
		panel.repaint();
	}

	private String freeName(String base) {
		String name = base;
		for (int i = 2; hasTrack(name); i++)
			name = base + " " + i;
		return name;
	}

	private boolean hasTrack(String name) {
		for (TTrack t : panel.getTracks())
			if (name.equals(t.getName()))
				return true;
		return false;
	}

	private TapeStep tapeStep() {
		return tape == null ? null : (TapeStep) tape.getStep(panel.getFrameNumber());
	}

	private void swapEnds() {
		TapeStep s = tapeStep();
		if (s == null || timer != null)
			return;
		XMLControl before = new XMLControlElement(tape);
		setTape(panel.getFrameNumber(), s.getEnd2().getX(), s.getEnd2().getY(), s.getEnd1().getX(), s.getEnd1().getY());
		Undo.postTrackEdit(tape, before);
		tape.invalidateData(null);
		panel.repaint();
	}

	private void setTape(int frame, double x1, double y1, double x2, double y2) {
		int n = tape.isFixedPosition() ? 0 : frame;
		TapeStep s = (TapeStep) tape.createStep(n, x1, y1, x2, y2);
		s.worldLength = s.getTapeLength(true);
		s.erase();
	}

	// ---------------------------------------------------------------- tracking

	void run() {
		if (timer != null)
			return;
		if (!panel.getTracks().contains(tape))
			start();
		VideoPlayer player = panel.getPlayer();
		VideoClip clip = player.getVideoClip();
		player.stop();
		int frame = panel.getFrameNumber();
		if (!clip.includesFrame(frame)) {
			status.setText("This frame is outside the clip.");
			return;
		}
		TapeStep s = tapeStep();
		TPoint a = s.getEnd1(), b = s.getEnd2();
		double px = a.getX(), py = a.getY();
		try {
			tracker = new EdgeTracker(px, py, b.getX(), b.getY(), EdgeTracker.Kind.values()[look.getSelectedIndex()],
					Math.toRadians(((Number) turn.getValue()).doubleValue()));
		} catch (IllegalArgumentException e) {
			status.setText(e.getMessage());
			return;
		}
		tapeBefore = new XMLControlElement(tape);
		coordsBefore = null;
		tipBefore = null;
		if (markTip.isSelected()) {
			if (tip == null || !panel.getTracks().contains(tip)) {
				tip = new PointMass();
				tip.setDefaultNameAndColor(panel, " "); //$NON-NLS-1$
				panel.addTrack(tip);
				tip.setName(freeName(tape.getName() + " tip"));
			} else
				tipBefore = new XMLControlElement(tip);
		} else
			tip = null;
		if (moveOrigin.isSelected() && moveOrigin.isEnabled()) {
			ImageCoordSystem coords = panel.getCoords();
			int n = frame;
			if (Math.hypot(coords.getOriginX(n) - px, coords.getOriginY(n) - py) > 1e-6) {
				coordsBefore = new XMLControlElement(coords);
				coords.setFixedOrigin(true);
				coords.setAllOriginsXY(px, py);
			}
		}
		tape.setFixedPosition(false);
		step = clip.frameToStep(frame);
		lastFound = -1;
		angles.tailMap(frame, true).clear(); // tracking again from here
		warnSkipped = Tracker.warnSkippedStep;
		Tracker.warnSkippedStep = false;
		track.setText("Stop");
		swap.setEnabled(false);
		timer = new Timer(0, (e) -> {
			try {
				next();
			} catch (RuntimeException ex) {
				stop("Stopped: " + ex);
			}
		});
		timer.setCoalesce(true);
		timer.start();
	}

	private void next() {
		VideoPlayer player = panel.getPlayer();
		VideoClip clip = player.getVideoClip();
		if (step >= clip.getStepCount()) {
			stop("Done.");
			return;
		}
		int frame = clip.stepToFrame(step);
		if (player.getStepNumber() != step)
			player.setStepNumber(step);
		Video video = panel.getVideo();
		if (video == null || video.getFrameNumber() != frame)
			return; // not there yet
		BufferedImage img = video.getImage();
		int w = img.getWidth(), h = img.getHeight();
		EdgeTracker.Fit f = tracker.next(img.getRGB(0, 0, w, h, null, 0, w), w, h);
		if (!f.found) {
			if (lastFound < 0) {
				stop("No edge found along the tape. Lay it more exactly, or choose what the edge is.");
				return;
			}
			if (tracker.getMissed() >= GIVE_UP) {
				int last = lastFound;
				stop("Edge lost after frame " + last + ".");
				player.setStepNumber(clip.frameToStep(last));
				return;
			}
		} else {
			setTape(frame, f.x1, f.y1, f.x2, f.y2);
			if (tip != null) {
				boolean undo = tip.undoEnabled, auto = tip.autoTrackerMarking;
				tip.undoEnabled = false;
				tip.autoTrackerMarking = true; // derivatives once at the end
				tip.createStep(frame, f.x2, f.y2);
				tip.undoEnabled = undo;
				tip.autoTrackerMarking = auto;
			}
			double a = Math.toDegrees(((TapeStep) tape.getStep(frame)).getTapeAngle());
			Map.Entry<Integer, double[]> prev = angles.lowerEntry(frame);
			if (prev != null)
				a += 360 * Math.rint((prev.getValue()[0] - a) / 360);
			angles.put(frame, new double[] { a, Math.toDegrees(f.angleError) });
			lastFound = frame;
			status.setText(String.format(Locale.US, "Frame %d: %.2f\u00b0", frame, a));
		}
		step++;
	}

	private void stop(String message) {
		if (timer == null)
			return;
		timer.stop();
		timer = null;
		Tracker.warnSkippedStep = warnSkipped;
		track.setText("Track");
		swap.setEnabled(true);
		copy.setEnabled(!angles.isEmpty());
		if (lastFound >= 0)
			message += String.format(" %d frames, %.1f\u00b0 to %.1f\u00b0.", angles.size(), angles.firstEntry().getValue()[0],
					angles.lastEntry().getValue()[0]);
		status.setText("<html><body style='width:300px'>" + message + "</body></html>");
		if (tip != null) {
			tip.updateDerivatives();
			tip.fireStepsChanged();
			if (tipBefore != null)
				Undo.postTrackEdit(tip, tipBefore);
		}
		if (coordsBefore != null)
			Undo.postTrackAndCoordsEdit(tape, tapeBefore, coordsBefore);
		else
			Undo.postTrackEdit(tape, tapeBefore);
		tape.invalidateData(null);
		tape.fireStepsChanged();
		panel.changed = true;
		dialog.pack();
		panel.repaint();
	}

	private void finish() {
		if (timer != null)
			stop("Stopped.");
		panel.removeDrawable(pivotMark);
		panel.repaint();
	}

	boolean isRunning() {
		return timer != null;
	}

	/** frame, time, angle and its error, tab separated */
	String table() {
		VideoPlayer player = panel.getPlayer();
		VideoClip clip = player.getVideoClip();
		StringBuilder sb = new StringBuilder("frame\tt (s)\tangle (deg)\tangle error (deg)\n");
		for (Map.Entry<Integer, double[]> e : angles.entrySet())
			sb.append(String.format(Locale.US, "%d\t%.6f\t%.4f\t%.4f\n", e.getKey(),
					player.getStepTime(clip.frameToStep(e.getKey())) / 1000, e.getValue()[0], e.getValue()[1]));
		return sb.toString();
	}
}
