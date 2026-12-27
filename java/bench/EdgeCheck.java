import java.awt.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.util.Random;

import org.opensourcephysics.media.core.EdgeTracker;
import org.opensourcephysics.media.core.EdgeTracker.*;

/**
 * EdgeTracker on rendered frames with a known angle: a thin dark rod, a bright
 * rod and the side of a grey plate swing like a pendulum over a cluttered
 * background with noise, blur and colour flicker. Prints the RMS and largest
 * angle error in degrees and the frames on which the edge was lost.
 */
public class EdgeCheck {
	public static void main(String[] args) {
		boolean ok = true;
		String[] looks = { "dark rod", "bright rod", "plate side" };
		for (int look = 0; look < 3; look++)
			for (double speed : new double[] { 2, 9 }) {
				double px = 320.5, py = 90.5, L = 260;
				EdgeTracker t = null;
				double se = 0, max = 0;
				int lost = 0, n = 60;
				Random rnd = new Random(5);
				long ns = 0;
				for (int f = 0; f < n; f++) {
					double a = Math.toRadians(-90 + 50 * Math.cos(f * speed / 50));
					int[] p = render(look, px, py, L, a, f, rnd);
					if (t == null) // drawn by hand: a pixel or two off
						t = new EdgeTracker(px + 1, py - 1, px + L * Math.cos(a) + 1.5, py - L * Math.sin(a) + 1, Kind.AUTO,
								Math.toRadians(10));
					long t0 = System.nanoTime();
					Fit r = t.next(p, 640, 480);
					ns += System.nanoTime() - t0;
					if (!r.found) {
						lost++;
						continue;
					}
					double e = Math.toDegrees(Math.IEEEremainder(r.angle - a, 2 * Math.PI));
					se += e * e;
					max = Math.max(max, Math.abs(e));
				}
				double rms = Math.sqrt(se / Math.max(1, n - lost));
				boolean good = lost == 0 && max < 0.25;
				ok &= good;
				System.out.printf("%s %-10s up to %.0f deg/frame  found as %-11s rms %.3f  max %.3f deg  lost %d/%d  %.1f ms/frame%n",
						good ? "ok  " : "FAIL", looks[look], speed, t.getKind(), rms, max, lost, n, ns / 1e6 / n);
			}
		System.exit(ok ? 0 : 1);
	}

	static int[] render(int look, double px, double py, double L, double a, int f, Random rnd) {
		BufferedImage im = new BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = im.createGraphics();
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
		g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
		int base = look == 1 ? 90 : 190;
		g.setPaint(new GradientPaint(0, 0, new Color(base, base, base), 640, 480, new Color(base - 30, base - 30, base - 30)));
		g.fillRect(0, 0, 640, 480);
		g.setColor(new Color(110, 110, 115)); // post and shelf behind
		g.fillRect(300, 60, 18, 400);
		g.fillRect(0, 300, 640, 9);
		double ex = px + L * Math.cos(a), ey = py - L * Math.sin(a);
		if (look == 2) {
			double nx = -70 * Math.sin(a), ny = -70 * Math.cos(a);
			Path2D q = new Path2D.Double();
			q.moveTo(px, py);
			q.lineTo(ex, ey);
			q.lineTo(ex + nx, ey + ny);
			q.lineTo(px + nx, py + ny);
			q.closePath();
			g.setColor(new Color(60, 60, 70));
			g.fill(q);
		} else {
			g.setColor(look == 0 ? new Color(35, 35, 40) : new Color(235, 235, 225));
			g.setStroke(new BasicStroke(4f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER));
			g.draw(new Line2D.Double(px, py, ex, ey));
		}
		g.dispose();
		int[] p = im.getRGB(0, 0, 640, 480, null, 0, 640), o = new int[p.length];
		double blue = f % 5 < 2 ? 0.72 : 1, all = f % 3 == 0 ? 0.92 : 1; // lamp flicker
		double[] k = { all, all, all * blue };
		for (int y = 1; y < 479; y++)
			for (int x = 1; x < 639; x++) {
				int c = 0;
				for (int b = 0; b < 3; b++) {
					int s = 16 - 8 * b, i = y * 640 + x;
					double v = (4 * (p[i] >> s & 255) + (p[i - 1] >> s & 255) + (p[i + 1] >> s & 255) + (p[i - 640] >> s & 255)
							+ (p[i + 640] >> s & 255)) / 8.0;
					c |= (int) Math.max(0, Math.min(255, v * k[b] + 4 * rnd.nextGaussian() + .5)) << s;
				}
				o[y * 640 + x] = c;
			}
		return o;
	}
}
