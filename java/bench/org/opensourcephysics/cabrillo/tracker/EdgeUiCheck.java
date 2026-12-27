package org.opensourcephysics.cabrillo.tracker;

import java.awt.Component;
import java.awt.Frame;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;

import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;

import org.opensourcephysics.controls.XMLControl;
import org.opensourcephysics.controls.XMLControlElement;
import org.opensourcephysics.media.core.PatternGeometry;

/**
 * Track Edge in a real Tracker window:
 *
 *   EdgeUiCheck video firstFrame pivotX pivotY endX endY outDir [boardFrame squareMm]
 *
 * Lays the tape along the edge, presses Track, writes the angle table and pictures
 * of the window and the dialog, and checks undo, tracking again and save/load. With a
 * board frame it first calibrates from the pattern there, with perspective correction.
 */
public class EdgeUiCheck {
	static TrackerPanel panel;

	public static void main(String[] a) throws Exception {
		Thread t = new Thread(() -> {
			try {
				check(a);
			} catch (Throwable e) {
				e.printStackTrace();
				System.out.println("CHECK FAIL " + e);
			}
			Runtime.getRuntime().halt(0);
		});
		t.setDaemon(true);
		t.start();
		Tracker.main(new String[] { a[0] });
	}

	static void check(String[] a) throws Exception {
		for (int i = 0; i < 200 && panel == null; i++) {
			Thread.sleep(200);
			SwingUtilities.invokeAndWait(() -> {
				for (Frame f : Frame.getFrames())
					if (f instanceof TFrame && f.isVisible() && ((TFrame) f).getSelectedPanel() != null
							&& ((TFrame) f).getSelectedPanel().getVideo() != null)
						panel = ((TFrame) f).getSelectedPanel();
			});
		}
		Thread.sleep(2500);
		int first = Integer.parseInt(a[1]);
		double[] p = new double[4];
		for (int i = 0; i < 4; i++)
			p[i] = Double.parseDouble(a[2 + i]);
		if (a.length > 8)
			SwingUtilities.invokeAndWait(() -> {
				panel.getPlayer().setStepNumber(panel.getPlayer().getVideoClip().frameToStep(Integer.parseInt(a[7])));
				BufferedImage b = panel.getVideo().getImage();
				int w = b.getWidth(), h = b.getHeight();
				double[] d = new double[16000];
				int n = org.opensourcephysics.media.core.NativeMatcher.findCheckerboard(b.getRGB(0, 0, w, h, null, 0, w), w, h, d);
				PatternGeometry g = PatternGeometry.fromCorners(d, n, w, h, Double.parseDouble(a[8]));
				PatternCalibration.apply(panel, g, true, "mm");
				// the given points, in the corrected image
				for (int i = 0; i < 4; i += 2) {
					double[] q = onBoard(g.H, p[i] - 0.5, p[i + 1] - 0.5);
					p[i] = g.rectOriginX + g.rectScale * q[0];
					p[i + 1] = g.rectOriginY - g.rectScale * q[1];
				}
			});
		EdgeTracking[] e = new EdgeTracking[1];
		SwingUtilities.invokeAndWait(() -> {
			panel.getPlayer().setStepNumber(panel.getPlayer().getVideoClip().frameToStep(first));
			EdgeTracking.show(panel);
		});
		Thread.sleep(500);
		SwingUtilities.invokeAndWait(() -> {
			e[0] = find();
			TapeStep s = (TapeStep) e[0].tape.getStep(first);
			s.getEnd1().setXY(p[0], p[1]);
			s.getEnd2().setXY(p[2], p[3]);
			panel.repaint();
		});
		Thread.sleep(300);
		File dir = new File(a[6]);
		picture(e[0].dialog, new File(dir, "ui_before.png"));
		long t0 = System.nanoTime();
		SwingUtilities.invokeAndWait(() -> e[0].track.doClick());
		wait(e[0]);
		System.out.printf("CHECK tracked %d frames in %.1f s; %s%n", e[0].angles.size(), (System.nanoTime() - t0) / 1e9,
				e[0].status.getText().replaceAll("<[^>]*>", ""));
		String table = e[0].table();
		Files.writeString(new File(dir, "ui_table.txt").toPath(), table);
		Thread.sleep(500);
		SwingUtilities.invokeAndWait(() -> {
			int n = 0;
			for (Step s : e[0].tip.getSteps())
				if (s != null)
					n++;
			System.out.println("CHECK tip steps " + n + " name " + e[0].tip.getName() + ", tape " + e[0].tape.getName() + " fixed "
					+ e[0].tape.isFixedPosition());
			panel.getPlayer().setStepNumber(panel.getPlayer().getVideoClip().frameToStep(a.length > 8 ? first + 67 : (first + e[0].angles.lastKey()) / 2));
		});
		Thread.sleep(500);
		picture(e[0].dialog, new File(dir, "ui_after.png"));
		picture(panel.getTFrame(), new File(dir, "ui_window.png"));
		SwingUtilities.invokeAndWait(() -> {
			XMLControl c = new XMLControlElement(e[0].tape), d = new XMLControlElement(e[0].tip);
			TapeMeasure t = (TapeMeasure) new XMLControlElement(c.toXML()).loadObject(null);
			PointMass m = (PointMass) new XMLControlElement(d.toXML()).loadObject(null);
			double worst = 0;
			for (int n : e[0].angles.keySet()) {
				TapeStep x = (TapeStep) e[0].tape.getStep(n), y = (TapeStep) t.getStep(n);
				worst = Math.max(worst, x.getEnd2().distance(y.getEnd2()));
				worst = Math.max(worst, ((PositionStep) e[0].tip.getStep(n)).getPosition().distance(((PositionStep) m.getStep(n)).getPosition()));
			}
			System.out.println("CHECK saved and loaded: largest difference " + worst + " px");
		});
		// again over the same frames: same result, no doubled tracks
		int tracks = panel.getTracks().size();
		SwingUtilities.invokeAndWait(() -> {
			panel.getPlayer().setStepNumber(panel.getPlayer().getVideoClip().frameToStep(first));
			e[0].track.doClick();
		});
		wait(e[0]);
		System.out.println("CHECK tracked again: tracks " + tracks + " -> " + panel.getTracks().size() + ", frames " + e[0].angles.size()
				+ ", largest change " + change(table, e[0].table()) + " deg");
		SwingUtilities.invokeAndWait(() -> {
			TapeStep s = (TapeStep) e[0].tape.getStep(first + 40);
			double x = s.getEnd2().x;
			int k = 0;
			while (Undo.canUndo(panel) && k++ < 8)
				Undo.undo(panel);
			System.out.println("CHECK undo steps " + k + ", tracks left " + panel.getTracks().size() + ", exceptions none");
		});
	}

	/** image point to board point: solves H (u, v, 1) ~ (x, y, 1) */
	static double[] onBoard(double[] h, double x, double y) {
		double a = h[0] - x * h[6], b = h[1] - x * h[7], c = x * h[8] - h[2];
		double d = h[3] - y * h[6], e = h[4] - y * h[7], f = y * h[8] - h[5];
		double k = a * e - b * d;
		return new double[] { (c * e - b * f) / k, (a * f - c * d) / k };
	}

	static double change(String a, String b) {
		String[] x = a.split("\n"), y = b.split("\n");
		double m = 0;
		for (int i = 1; i < Math.min(x.length, y.length); i++)
			m = Math.max(m, Math.abs(Double.parseDouble(x[i].split("\t")[2]) - Double.parseDouble(y[i].split("\t")[2])));
		return m;
	}

	static EdgeTracking find() {
		try {
			java.lang.reflect.Field f = EdgeTracking.class.getDeclaredField("OPEN");
			f.setAccessible(true);
			return ((java.util.Map<?, EdgeTracking>) f.get(null)).get(panel);
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	static void wait(EdgeTracking e) throws Exception {
		Thread.sleep(200);
		for (int i = 0; i < 400 && e.isRunning(); i++)
			Thread.sleep(100);
	}

	static void picture(Component c, File f) throws Exception {
		SwingUtilities.invokeAndWait(() -> {
			BufferedImage b = new BufferedImage(c.getWidth(), c.getHeight(), BufferedImage.TYPE_INT_RGB);
			Graphics2D g = b.createGraphics();
			c.printAll(g);
			g.dispose();
			try {
				ImageIO.write(b, "png", f);
			} catch (Exception e) {
				throw new RuntimeException(e);
			}
		});
	}
}
