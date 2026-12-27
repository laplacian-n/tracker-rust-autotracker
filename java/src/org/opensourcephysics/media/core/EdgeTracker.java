package org.opensourcephysics.media.core;

/**
 * patched (new): follows a straight edge that turns about a pivot (a book cover,
 * a rod, a pendulum arm) from frame to frame and measures its angle.
 *
 * A template of a small end point fails when the point is tiny, turns or passes
 * something of its own colour. Here the whole length of the edge is used: at each
 * frame the angle is found where the brightness across the line, averaged along
 * it, looks most like the edge; then the edge is located across the line at every
 * pixel of its length and a straight line is fitted to those positions, ignoring
 * outliers. Only differences across the line count, so lamp flicker, which
 * changes the whole neighbourhood together, hardly matters.
 *
 * What lies behind the edge changes as it turns: a book cover is a dark line
 * before a bright wall and then a grey face above a black shadow. While the edge
 * is seen well its other looks at the same place are learnt too, with how far
 * beside the line they lie, and when the present look fades a learnt one takes over.
 *
 * Positions are Tracker image coordinates (the centre of the first pixel is 0.5,
 * 0.5; y down). Angles are radians, counter-clockwise from the image x-axis.
 */
public final class EdgeTracker {

	/** what the edge looks like across the line */
	public enum Kind {
		AUTO, DARK_LINE, BRIGHT_LINE, STEP
	}

	public static final class Fit {
		/** false when the edge was not found on this frame */
		public boolean found;
		/** direction from the pivot to the end; continuous from frame to frame */
		public double angle;
		/** standard error of the angle from the scatter along the line (radians) */
		public double angleError;
		/** near end (beside the pivot) and far end (the edge's length along the line) */
		public double x1, y1, x2, y2;
		/** contrast of the edge relative to the first frame */
		public double strength;
		/** part of the length on which the edge was seen (0-1) */
		public double coverage;
		private double offset; // across the line, at the pivot
	}

	private static final double DW = 0.25;
	private static final int HALF = 48; // samples each side of the line: 12 px
	private static final int NW = 2 * HALF + 1;

	private final double px, py, length;
	private final double maxTurn;
	private final double r0, r1;
	private Kind kind; // the look being measured, of current or of another one being tried
	private int side; // samples from the line to its surroundings
	private int sign = 1;
	private double shift; // where this look lies beside the line through the pivot (px)
	private Look current;
	private Look[] others;
	private double angle, turn;
	private int missed;
	private double pivotOffset; // of the edge from the pivot, across it (px); drifts slowly
	private boolean started;

	private int[] rgb;
	private int w, h;

	/**
	 * @param pivotX,pivotY the fixed end of the edge
	 * @param endX,endY     the far end on the first frame
	 * @param kind          look of the edge, or AUTO
	 * @param maxTurn       largest turn between frames (radians) apart from steady turning
	 */
	public EdgeTracker(double pivotX, double pivotY, double endX, double endY, Kind kind, double maxTurn) {
		px = pivotX - 0.5;
		py = pivotY - 0.5;
		length = Math.hypot(endX - pivotX, endY - pivotY);
		if (!(length >= 20))
			throw new IllegalArgumentException("The edge must be at least 20 pixels long."); //$NON-NLS-1$
		angle = Math.atan2(pivotY - endY, endX - pivotX);
		this.kind = kind;
		this.maxTurn = maxTurn;
		// the hinge and the tip themselves are left out
		r0 = 0.3 * length;
		r1 = 0.94 * length;
	}

	public Kind getKind() {
		return current == null ? kind : current.kind;
	}

	/** one way the edge can look, and where that look lies relative to the line first tracked */
	private static final class Look {
		final Kind kind;
		final int side, sign;
		double strength; // usual contrast
		double across, turned; // offset (px) and angle (radians) from the edge
		int seen;

		Look(Kind kind, int side, int sign) {
			this.kind = kind;
			this.side = side;
			this.sign = sign;
		}
	}

	private void use(Look l) {
		kind = l.kind;
		side = l.side;
		sign = l.sign;
		shift = l.across;
	}

	/** frames in a row on which the edge was not found */
	public int getMissed() {
		return missed;
	}

	/** Measures the next frame (0xRRGGBB pixels, row-major). The first call settles the look of the edge. */
	public Fit next(int[] pixels, int width, int height) {
		rgb = pixels;
		w = width;
		h = height;
		if (!started)
			learn();
		double expected = angle + turn * (missed + 1);
		double range = started ? maxTurn + 0.5 * Math.abs(turn) : Math.toRadians(4);
		if (!started) {
			Fit f = fit(search(expected, range), null);
			started = f.found = f.strength > 4 && f.coverage > 0.35;
			if (started) {
				angle = f.angle;
				current = new Look(kind, side, sign);
				pivotOffset = f.offset;
				current.strength = f.strength;
				current.seen = 1;
				others = new Look[] { new Look(Kind.DARK_LINE, 14, 1), new Look(Kind.BRIGHT_LINE, 14, 1),
						new Look(Kind.STEP, 8, 1), new Look(Kind.STEP, 8, -1) };
			}
			f.strength = started ? 1 : 0;
			return f;
		}
		Fit f = look(current, expected, range);
		if (!f.found || f.strength < 0.4) {
			// fading: a look learnt earlier may show the edge better, near where it should be
			double near = Math.min(range, Math.max(Math.toRadians(2.5), 0.6 * Math.abs(turn)));
			double centre = f.found ? f.angle : expected;
			Look best = null;
			for (Look l : others) {
				if (l.seen < 3)
					continue;
				Fit g = look(l, centre, near);
				if (g.found && g.strength * g.coverage > 1.2 * (f.found ? f.strength * f.coverage : 0)) {
					f = g;
					best = l;
				}
			}
			if (best != null) {
				for (int i = 0; i < others.length; i++)
					if (others[i] == best)
						others[i] = current;
				current = best;
			}
		}
		if (f.found) {
			double t = (f.angle - angle) / (missed + 1);
			turn = turn == 0 ? t : 0.4 * turn + 0.6 * t;
			angle = f.angle;
			pivotOffset += 0.3 * (f.offset - pivotOffset);
			missed = 0;
			if (f.strength > 0.4)
				learnOthers(f);
		} else {
			missed++;
			f.angle = expected;
		}
		return f;
	}

	/** Looks for the edge by one of its looks; the fit is of the edge itself. */
	private Fit look(Look l, double t0, double range) {
		use(l);
		Fit f = fit(search(t0 + l.turned, range), l);
		f.strength /= l.strength;
		f.found = f.strength > 0.3 && f.coverage > 0.35 && Math.abs(f.angle - t0) <= range + 0.01;
		return f;
	}

	/** Measures the other looks where the edge has just been found. */
	private void learnOthers(Fit edge) {
		for (Look l : others) {
			if (l.kind == current.kind && l.sign == current.sign)
				continue;
			use(l);
			shift = 0;
			Fit g = fit(edge.angle, null);
			double turned = g.angle - edge.angle;
			if (!(g.strength > 5) || g.coverage < 0.5 || Math.abs(turned) > Math.toRadians(1))
				continue;
			// distance beside the edge, halfway along
			double x = (g.x1 + g.x2) / 2 - (edge.x1 + edge.x2) / 2, y = (g.y1 + g.y2) / 2 - (edge.y1 + edge.y2) / 2;
			double across = x * Math.sin(edge.angle) + y * Math.cos(edge.angle);
			if (Math.abs(across) > 4)
				continue;
			if (l.seen > 0 && Math.abs(across - l.across) > 1.5)
				l.seen = 0; // some other line
			double k = 1.0 / Math.min(8, ++l.seen);
			l.strength += k * (g.strength - l.strength);
			l.across += k * (across - l.across);
			l.turned += k * (turned - l.turned);
		}
	}

	// ---------------------------------------------------------------- brightness across the line

	private double at(double x, double y) {
		if (x < 0 || y < 0 || x > w - 1 || y > h - 1)
			return Double.NaN;
		int i = Math.min((int) x, w - 2), j = Math.min((int) y, h - 2), k = j * w + i;
		double a = x - i, b = y - j;
		return (1 - b) * ((1 - a) * grey(rgb[k]) + a * grey(rgb[k + 1]))
				+ b * ((1 - a) * grey(rgb[k + w]) + a * grey(rgb[k + w + 1]));
	}

	private static double grey(int c) {
		return ((c >> 16 & 255) + (c >> 8 & 255) + (c & 255)) / 3.0;
	}

	/** brightness at offset sample k (across, positive clockwise side) of the point r along the line */
	private double across(double t, double r, int k) {
		double c = Math.cos(t), s = Math.sin(t), o = shift + (k - HALF) * DW;
		return at(px + r * c + o * s, py - r * s + o * c);
	}

	/** how much the brightness around sample k looks like the edge, for one row across the line */
	private double feature(double[] q, int k) {
		if (k - side - 1 < 0 || k + side + 1 >= NW)
			return 0;
		double a = q[k - side], b = q[k + side];
		double v;
		if (kind == Kind.STEP)
			v = sign * (b - a);
		else {
			double m = (q[k - 2] + q[k] + q[k + 2]) / 3;
			v = kind == Kind.BRIGHT_LINE ? m - Math.max(a, b) : Math.min(a, b) - m;
		}
		return Double.isNaN(v) ? 0 : v;
	}

	private static double limit(double v) {
		return v < -10 ? -10 : v > 40 ? 40 : v; // no single bright spot decides
	}

	private double score(double t, double dr) {
		double sum = 0;
		int n = 0;
		double[] q = new double[NW];
		int[] need = kind == Kind.STEP ? new int[] { HALF - side, HALF + side }
				: new int[] { HALF - side, HALF - 2, HALF, HALF + 2, HALF + side };
		for (double r = r0; r <= r1; r += dr, n++) {
			for (int k : need)
				q[k] = across(t, r, k);
			sum += limit(feature(q, HALF));
		}
		return sum / n;
	}

	/** Chooses the kind of edge and its width on the first frame, at the line the user drew. */
	private void learn() {
		Kind asked = kind;
		double best = Double.NEGATIVE_INFINITY;
		Kind bestKind = Kind.DARK_LINE;
		int bestSide = 14, bestSign = 1;
		for (Kind k : asked == Kind.AUTO ? new Kind[] { Kind.DARK_LINE, Kind.BRIGHT_LINE, Kind.STEP } : new Kind[] { asked }) {
			for (int s : k == Kind.STEP ? new int[] { 8, 12 } : new int[] { 10, 14, 20, 28 }) {
				for (int g : k == Kind.STEP ? new int[] { 1, -1 } : new int[] { 1 }) {
					kind = k;
					side = s;
					sign = g;
					double v = score(search(angle, Math.toRadians(3)), 1);
					// a line shows a step on each of its sides; prefer the line, and the narrowest that will do
					if (k == Kind.STEP)
						v *= 0.6;
					if (v > best * (best > 0 ? 1.15 : 0.85)) {
						best = v;
						bestKind = k;
						bestSide = s;
						bestSign = g;
					}
				}
			}
		}
		kind = bestKind;
		side = bestSide;
		sign = bestSign;
	}

	/** the angle within range of t0 at which the line looks most like the edge */
	private double search(double t0, double range) {
		double step = 0.5 / length, best = t0, max = Double.NEGATIVE_INFINITY;
		int n = (int) Math.ceil(range / step);
		for (int i = -n; i <= n; i++) {
			double t = t0 + i * step, far = (double) i / Math.max(1, n);
			double v = score(t, 2);
			v -= 0.15 * Math.abs(v) * far * far; // of equals, the one nearest the expected angle
			if (v > max) {
				max = v;
				best = t;
			}
		}
		return best;
	}

	// ---------------------------------------------------------------- line fit

	/** Fits the present look near angle t; for a look of the edge, moved back onto the edge. */
	private Fit fit(double t, Look l) {
		int n = (int) (r1 - r0) + 1;
		double[] pos = new double[n], weight = new double[n], strength = new double[n], q = new double[NW], v = new double[NW];
		double[] line = new double[4];
		Fit f = new Fit();
		for (int pass = 0; pass < 5; pass++) {
			int reach = pass == 0 && l != null ? 28 : 16; // 7 then 4 px each side of the line
			for (int i = 0; i < n; i++) {
				for (int k = 0; k < NW; k++)
					q[k] = across(t, r0 + i, k);
				int peak = HALF;
				double most = 0;
				for (int k = HALF - reach; k <= HALF + reach; k++) {
					v[k] = Math.max(0, feature(q, k));
					// of several borders (an edge and its shadow), the one nearer the line
					double near = (double) (k - HALF) / reach;
					double look = v[k] * (1 - 0.6 * near * near);
					if (look > most) {
						most = look;
						peak = k;
					}
				}
				strength[i] = v[peak];
				// centre of the upper half of the peak
				double sw = 0, sp = 0;
				for (int k = peak; k <= HALF + reach && v[k] > 0.5 * v[peak]; k++) {
					double g = v[k] - 0.5 * v[peak];
					sw += g;
					sp += g * k;
				}
				for (int k = peak - 1; k >= HALF - reach && v[k] > 0.5 * v[peak]; k--) {
					double g = v[k] - 0.5 * v[peak];
					sw += g;
					sp += g * k;
				}
				pos[i] = sw > 0 ? (sp / sw - HALF) * DW : 0;
				boolean inside = peak > HALF - reach && peak < HALF + reach;
				weight[i] = inside ? Math.max(0, Math.min(30, v[peak] - 6)) : 0;
			}
			line = robustLine(pos, weight, 0, 0);
			if (l != null && l.strength > 0) {
				// a ragged edge (blur, compression) leaves the angle open: the pivot, which
				// hardly moves, then helps to settle it
				double ragged = scatter(pos, weight, line) / 0.35;
				line = robustLine(pos, weight, pivotOffset + 0.5 * length * l.turned, 0.1 * Math.min(1, ragged * ragged));
			}
			double dt = -Math.atan(line[0]);
			t += dt;
			if (pass > 0 && Math.abs(dt) < 1e-6)
				break;
		}
		int seen = 0;
		double sum = 0;
		for (int i = 0; i < n; i++) {
			if (weight[i] > 1 && Math.abs(pos[i] - line[1] - line[0] * (r0 + i)) < 1.5) {
				seen++;
				sum += Math.min(40, strength[i]);
			}
		}
		f.angle = t;
		f.angleError = line[2];
		f.coverage = (double) seen / n;
		f.strength = sum / n;
		double o = shift + line[1];
		if (l != null) {
			t -= l.turned;
			o -= l.across + 0.5 * length * l.turned; // (the line's offset is at the pivot, 'across' halfway along)
			f.angle = t;
		}
		f.offset = o;
		double c = Math.cos(t), s = Math.sin(t);
		f.x1 = px + o * s + 0.5;
		f.y1 = py + o * c + 0.5;
		f.x2 = f.x1 + length * c;
		f.y2 = f.y1 - length * s;
		return f;
	}

	/** median distance of the positions from the line */
	private double scatter(double[] pos, double[] weight, double[] line) {
		double[] e = new double[pos.length];
		int m = 0;
		for (int i = 0; i < pos.length; i++)
			if (weight[i] > 1)
				e[m++] = Math.abs(pos[i] - line[0] * (r0 + i) - line[1]);
		if (m == 0)
			return 0;
		java.util.Arrays.sort(e, 0, m);
		return e[m / 2];
	}

	/**
	 * Least squares pos = a r + b with outliers weighted down; returns {a, b, error
	 * of a}. Starts from the line most positions agree on, so that a shadow along part
	 * of the length does not pull it. trust: weight of the line's position atPivot at
	 * r = 0, as a part of all the others' weight.
	 */
	private double[] robustLine(double[] pos, double[] weight, double atPivot, double trust) {
		int n = pos.length;
		double[] k = weight.clone();
		double most = 0;
		int step = Math.max(1, n / 24);
		for (int i = 0; i < n; i += step)
			for (int j = i + n / 3; j < n; j += step) {
				if (weight[i] <= 0 || weight[j] <= 0)
					continue;
				double a = (pos[j] - pos[i]) / (j - i), agree = 0;
				for (int m = 0; m < n; m += 2) {
					double e = pos[m] - pos[i] - a * (m - i);
					if (e < 1 && e > -1)
						agree += weight[m] * (1 - e * e);
				}
				if (agree > most) {
					most = agree;
					for (int m = 0; m < n; m++) {
						double z = (pos[m] - pos[i] - a * (m - i)) / 0.4;
						k[m] = weight[m] / (1 + z * z);
					}
				}
			}
		double a = 0, b = 0, se = 0;
		for (int it = 0; it < 8; it++) {
			double kp = 0;
			for (int i = 0; i < n; i++)
				kp += trust * k[i];
			double s = 1e-9 + kp, sr = 0, sp = kp * atPivot;
			for (int i = 0; i < n; i++) {
				s += k[i];
				sr += k[i] * (r0 + i);
				sp += k[i] * pos[i];
			}
			double mr = sr / s, mp = sp / s, rr = 1e-9 + kp * mr * mr, rp = -kp * mr * (atPivot - mp), e2 = 0;
			int m = 0;
			for (int i = 0; i < n; i++) {
				double d = r0 + i - mr;
				rr += k[i] * d * d;
				rp += k[i] * d * (pos[i] - mp);
			}
			a = rp / rr;
			b = mp - a * mr;
			for (int i = 0; i < n; i++) {
				double e = pos[i] - a * (r0 + i) - b;
				e2 += k[i] * e * e;
				if (k[i] > 0.5)
					m++;
				double z = e / 0.4;
				k[i] = weight[i] / (1 + z * z);
			}
			// neighbouring rows share pixels: count about a third as independent
			se = m > 6 ? Math.sqrt(3 * e2 / s / m) / Math.sqrt(rr / s) : Double.POSITIVE_INFINITY;
		}
		return new double[] { a, b, se };
	}
}
