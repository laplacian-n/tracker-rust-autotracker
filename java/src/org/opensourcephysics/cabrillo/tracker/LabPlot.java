package org.opensourcephysics.cabrillo.tracker;

import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Image;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.awt.Stroke;
import java.awt.Toolkit;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.StringSelection;
import java.awt.datatransfer.Transferable;
import java.awt.geom.GeneralPath;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

import javax.imageio.ImageIO;
import javax.swing.BorderFactory;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JColorChooser;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.table.DefaultTableModel;

import org.opensourcephysics.display.DrawingPanel;
import org.opensourcephysics.display.Measurable;
import org.opensourcephysics.display.PlottingPanel;
import org.opensourcephysics.numerics.SuryonoParser;

/**
 * patched (new): View > Lab Plot...
 *
 * Plots lab results the way they are reported: repeated runs per value become
 * a mean with an S.D. error bar, theory is typed as a formula in x (or pasted
 * as a table, e.g. a numerical solution), the space between two curves can be
 * shaded, and the plot is exported as a PNG at several times screen
 * resolution. Drawn with Tracker's own PlottingPanel, so axes, grid and fonts
 * match Tracker's plots and Data Tool.
 *
 * A plot is saved as a .labplot file (java.util.Properties, UTF-8). Headless:
 * java -cp tracker-native.jar org.opensourcephysics.cabrillo.tracker.LabPlot in.labplot out.png [w h scale]
 */
public final class LabPlot {

	static final String[] MODES = { "auto", "x, run 1..n", "x, y", "x, y, dy" };
	static final String[] MARKERS = { "circle", "square", "triangle", "diamond" };
	static final String[] STYLES = { "solid", "dashed", "dotted" };
	static final String[] CORNERS = { "top left", "top right", "bottom left", "bottom right", "hidden" };
	static final Color[] SERIES_COLORS = { new Color(200, 0, 0), new Color(0, 0, 200), new Color(0, 140, 0),
			new Color(170, 0, 170), new Color(220, 110, 0) };

	// ---------------------------------------------------------------- model

	/** Measured points: x and a mean with its S.D., from the pasted table. */
	static final class Series {
		String name = "Experiment", text = "";
		int mode, marker;
		Color color = SERIES_COLORS[0];
		boolean legend = true;
		// computed
		double[] x = {}, y = {}, dy = {};
		int[] n = {};
		String error;

		void parse() {
			error = null;
			List<double[]> rows = numericRows(text);
			int m = mode;
			if (m == 0 && !rows.isEmpty()) {
				int cols = rows.get(0).length;
				String head = text.strip().split("\\R", 2)[0].toLowerCase(Locale.ROOT);
				m = cols <= 2 ? 2 : cols == 3 && head.matches(".*\\b(dy|sd|s\\.d\\.|err|error|σ)\\b.*") ? 3 : 1;
			}
			int k = rows.size();
			x = new double[k]; y = new double[k]; dy = new double[k]; n = new int[k];
			for (int i = 0; i < k; i++) {
				double[] r = rows.get(i);
				x[i] = r[0];
				if (r.length < 2) {
					error = "Row " + (i + 1) + " has only an x value";
					y[i] = Double.NaN;
					continue;
				}
				if (m == 2 || m == 3) {
					y[i] = r[1];
					dy[i] = m == 3 && r.length > 2 ? Math.abs(r[2]) : 0;
					n[i] = 1;
				} else {
					double s = 0, ss = 0;
					int c = r.length - 1;
					for (int j = 1; j <= c; j++)
						s += r[j];
					double mean = s / c;
					for (int j = 1; j <= c; j++)
						ss += (r[j] - mean) * (r[j] - mean);
					y[i] = mean;
					dy[i] = c > 1 ? Math.sqrt(ss / (c - 1)) : 0;
					n[i] = c;
				}
			}
		}
	}

	/** Theory: a formula in x, or a pasted x, y table joined by straight lines. */
	static final class Curve {
		String name = "Theory", expr = "x", text = "", fillTo = "";
		boolean table, legend = true;
		int style;
		Color color = Color.BLACK;
		double from = Double.NaN, to = Double.NaN;
		// computed
		SuryonoParser parser;
		double[] tx = {}, ty = {};
		String error;

		void parse() {
			error = null;
			parser = null;
			if (table) {
				List<double[]> rows = numericRows(text);
				rows.removeIf(r -> r.length < 2);
				rows.sort((a, b) -> Double.compare(a[0], b[0]));
				tx = new double[rows.size()];
				ty = new double[rows.size()];
				for (int i = 0; i < tx.length; i++) {
					tx[i] = rows.get(i)[0];
					ty[i] = rows.get(i)[1];
				}
				if (tx.length < 2)
					error = "The table needs at least 2 rows (x, y)";
				return;
			}
			try {
				parser = new SuryonoParser(expr.replace('×', '*').replace('−', '-'), "x");
				parser.evaluate(1.0);
			} catch (Exception e) {
				parser = null;
				error = "Formula error: " + e.getMessage();
			}
		}

		/** NaN outside the curve's x range (table) or where the formula is undefined. */
		double at(double x) {
			if (!Double.isNaN(from) && x < from || !Double.isNaN(to) && x > to)
				return Double.NaN;
			if (table) {
				if (tx.length < 2 || x < tx[0] || x > tx[tx.length - 1])
					return Double.NaN;
				int i = 1;
				while (i < tx.length - 1 && tx[i] < x)
					i++;
				double t = (x - tx[i - 1]) / (tx[i] - tx[i - 1]);
				return ty[i - 1] + t * (ty[i] - ty[i - 1]);
			}
			if (parser == null)
				return Double.NaN;
			double v = parser.evaluate(x);
			return Double.isFinite(v) ? v : Double.NaN;
		}

		double lo(double panelMin) {
			double a = table && tx.length > 0 ? Math.max(panelMin, tx[0]) : panelMin;
			return Double.isNaN(from) ? a : Math.max(a, from);
		}

		double hi(double panelMax) {
			double b = table && tx.length > 0 ? Math.min(panelMax, tx[tx.length - 1]) : panelMax;
			return Double.isNaN(to) ? b : Math.min(b, to);
		}
	}

	static final class Model {
		String title = "", xLabel = "x", yLabel = "y";
		String xMin = "", xMax = "", yMin = "", yMax = "";
		int legendCorner;
		final List<Series> series = new ArrayList<>();
		final List<Curve> curves = new ArrayList<>();

		Curve curve(String name) {
			for (Curve c : curves)
				if (c.name.equals(name))
					return c;
			return null;
		}

		void parseAll() {
			series.forEach(Series::parse);
			curves.forEach(Curve::parse);
		}

		void save(File f) throws IOException {
			Properties p = new Properties();
			p.setProperty("title", title);
			p.setProperty("x.label", xLabel);
			p.setProperty("y.label", yLabel);
			p.setProperty("x.min", xMin);
			p.setProperty("x.max", xMax);
			p.setProperty("y.min", yMin);
			p.setProperty("y.max", yMax);
			p.setProperty("legend", CORNERS[legendCorner]);
			for (int i = 0; i < series.size(); i++) {
				Series s = series.get(i);
				String k = "series." + i + ".";
				p.setProperty(k + "name", s.name);
				p.setProperty(k + "mode", Integer.toString(s.mode));
				p.setProperty(k + "marker", Integer.toString(s.marker));
				p.setProperty(k + "color", hex(s.color));
				p.setProperty(k + "legend", Boolean.toString(s.legend));
				p.setProperty(k + "data", s.text);
			}
			for (int i = 0; i < curves.size(); i++) {
				Curve c = curves.get(i);
				String k = "curve." + i + ".";
				p.setProperty(k + "name", c.name);
				p.setProperty(k + "type", c.table ? "table" : "formula");
				p.setProperty(k + "formula", c.expr);
				p.setProperty(k + "data", c.text);
				p.setProperty(k + "style", Integer.toString(c.style));
				p.setProperty(k + "color", hex(c.color));
				p.setProperty(k + "legend", Boolean.toString(c.legend));
				p.setProperty(k + "fill", c.fillTo);
				p.setProperty(k + "from", Double.isNaN(c.from) ? "" : Double.toString(c.from));
				p.setProperty(k + "to", Double.isNaN(c.to) ? "" : Double.toString(c.to));
			}
			try (Writer w = Files.newBufferedWriter(f.toPath(), StandardCharsets.UTF_8)) {
				p.store(w, "Tracker-Rust Lab Plot");
			}
		}

		static Model load(File f) throws IOException {
			Properties p = new Properties();
			try (Reader r = Files.newBufferedReader(f.toPath(), StandardCharsets.UTF_8)) {
				p.load(r);
			}
			Model m = new Model();
			m.title = p.getProperty("title", "");
			m.xLabel = p.getProperty("x.label", "x");
			m.yLabel = p.getProperty("y.label", "y");
			m.xMin = p.getProperty("x.min", "");
			m.xMax = p.getProperty("x.max", "");
			m.yMin = p.getProperty("y.min", "");
			m.yMax = p.getProperty("y.max", "");
			m.legendCorner = Math.max(0, List.of(CORNERS).indexOf(p.getProperty("legend", CORNERS[0])));
			for (int i = 0; p.containsKey("series." + i + ".name"); i++) {
				String k = "series." + i + ".";
				Series s = new Series();
				s.name = p.getProperty(k + "name");
				s.mode = parseInt(p.getProperty(k + "mode"), 0);
				s.marker = parseInt(p.getProperty(k + "marker"), 0);
				s.color = color(p.getProperty(k + "color"), SERIES_COLORS[i % SERIES_COLORS.length]);
				s.legend = !"false".equals(p.getProperty(k + "legend"));
				s.text = p.getProperty(k + "data", "");
				m.series.add(s);
			}
			for (int i = 0; p.containsKey("curve." + i + ".name"); i++) {
				String k = "curve." + i + ".";
				Curve c = new Curve();
				c.name = p.getProperty(k + "name");
				c.table = "table".equals(p.getProperty(k + "type"));
				c.expr = p.getProperty(k + "formula", "x");
				c.text = p.getProperty(k + "data", "");
				c.style = parseInt(p.getProperty(k + "style"), 0);
				c.color = color(p.getProperty(k + "color"), Color.BLACK);
				c.legend = !"false".equals(p.getProperty(k + "legend"));
				c.fillTo = p.getProperty(k + "fill", "");
				c.from = parseDouble(p.getProperty(k + "from", ""));
				c.to = parseDouble(p.getProperty(k + "to", ""));
				m.curves.add(c);
			}
			m.parseAll();
			return m;
		}
	}

	// ---------------------------------------------------------------- drawing

	/** Tracker's PlottingPanel, with a high-resolution export of the same drawing. */
	// left, top, right, bottom: room for the axis labels and for the "x 10^n" exponent at the right
	static final int[] GUTTERS = { 78, 28, 36, 66 };

	static final class Plot extends PlottingPanel {
		Plot() {
			super("x", "y", "");
			setAutoscaleMargin(0.08);
			// PlottingPanel resets its gutters from the axes' defaults whenever it lays out
			if (getAxes() instanceof org.opensourcephysics.display.axes.AbstractAxes)
				((org.opensourcephysics.display.axes.AbstractAxes) getAxes()).setDefaultGutters(GUTTERS[0], GUTTERS[1],
						GUTTERS[2], GUTTERS[3]);
			setPreferredGutters(GUTTERS[0], GUTTERS[1], GUTTERS[2], GUTTERS[3]);
		}

		/** Axis titles lie outside the plot area, where the panel clips its drawables, so they go on last. */
		AxisTitles titles;

		@Override
		protected void paintEverything(Graphics g) {
			super.paintEverything(g);
			if (titles != null) {
				Graphics2D g2 = (Graphics2D) g.create();
				g2.setClip(null);
				titles.draw(this, g2);
				g2.dispose();
			}
		}

		BufferedImage export(double scale) {
			int w = getWidth(), h = getHeight();
			BufferedImage im = new BufferedImage((int) Math.round(w * scale), (int) Math.round(h * scale),
					BufferedImage.TYPE_INT_RGB);
			Graphics2D g = im.createGraphics();
			g.setColor(Color.WHITE);
			g.fillRect(0, 0, im.getWidth(), im.getHeight());
			g.scale(scale, scale);
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
			g.setClip(0, 0, w, h);
			paintEverything(g);
			g.dispose();
			return im;
		}
	}

	static Stroke stroke(int style, float width) {
		switch (style) {
		case 1:
			return new BasicStroke(width, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 10, new float[] { 7, 5 }, 0);
		case 2:
			return new BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 10, new float[] { 1.5f, 4 }, 0);
		default:
			return new BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND);
		}
	}

	static void marker(Graphics2D g, int shape, double px, double py, double r, Color c) {
		java.awt.Shape s;
		switch (shape) {
		case 1:
			s = new Rectangle2D.Double(px - r, py - r, 2 * r, 2 * r);
			break;
		case 2: {
			Path2D.Double p = new Path2D.Double();
			p.moveTo(px, py - 1.2 * r);
			p.lineTo(px + 1.1 * r, py + 0.8 * r);
			p.lineTo(px - 1.1 * r, py + 0.8 * r);
			p.closePath();
			s = p;
			break;
		}
		case 3: {
			Path2D.Double p = new Path2D.Double();
			p.moveTo(px, py - 1.3 * r);
			p.lineTo(px + 1.3 * r, py);
			p.lineTo(px, py + 1.3 * r);
			p.lineTo(px - 1.3 * r, py);
			p.closePath();
			s = p;
			break;
		}
		default:
			s = new java.awt.geom.Ellipse2D.Double(px - r, py - r, 2 * r, 2 * r);
		}
		g.setColor(c);
		g.fill(s);
		g.setColor(c.darker());
		g.setStroke(new BasicStroke(1f));
		g.draw(s);
	}

	/** Mean points with S.D. bars; measurable so the plot autoscales to the data. */
	static final class SeriesDrawable implements Measurable {
		final Series s;

		SeriesDrawable(Series s) {
			this.s = s;
		}

		@Override
		public void draw(DrawingPanel panel, Graphics g0) {
			PlottingPanel p = (PlottingPanel) panel;
			Graphics2D g = (Graphics2D) g0.create();
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			for (int i = 0; i < s.x.length; i++) {
				if (!Double.isFinite(s.y[i]))
					continue;
				double px = p.xToGraphics(s.x[i]), py = p.yToGraphics(s.y[i]);
				if (s.dy[i] > 0) {
					double top = p.yToGraphics(s.y[i] + s.dy[i]), bot = p.yToGraphics(s.y[i] - s.dy[i]);
					g.setColor(s.color.darker());
					g.setStroke(new BasicStroke(1.2f));
					g.draw(new Line2D.Double(px, top, px, bot));
					g.draw(new Line2D.Double(px - 4, top, px + 4, top));
					g.draw(new Line2D.Double(px - 4, bot, px + 4, bot));
				}
				marker(g, s.marker, px, py, 4, s.color);
			}
			g.dispose();
		}

		@Override
		public boolean isMeasured() {
			return s.x.length > 0;
		}

		@Override
		public double getXMin() {
			double v = Double.MAX_VALUE;
			for (double x : s.x)
				v = Math.min(v, x);
			return v;
		}

		@Override
		public double getXMax() {
			double v = -Double.MAX_VALUE;
			for (double x : s.x)
				v = Math.max(v, x);
			return v;
		}

		@Override
		public double getYMin() {
			double v = Double.MAX_VALUE;
			for (int i = 0; i < s.y.length; i++)
				if (Double.isFinite(s.y[i]))
					v = Math.min(v, s.y[i] - s.dy[i]);
			return v;
		}

		@Override
		public double getYMax() {
			double v = -Double.MAX_VALUE;
			for (int i = 0; i < s.y.length; i++)
				if (Double.isFinite(s.y[i]))
					v = Math.max(v, s.y[i] + s.dy[i]);
			return v;
		}
	}

	/** A theory curve sampled across the visible x range, with an optional shaded band to another curve. */
	static final class CurveDrawable implements Measurable {
		final Curve c;
		final Model m;

		CurveDrawable(Curve c, Model m) {
			this.c = c;
			this.m = m;
		}

		@Override
		public void draw(DrawingPanel panel, Graphics g0) {
			PlottingPanel p = (PlottingPanel) panel;
			Graphics2D g = (Graphics2D) g0.create();
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			double a = c.lo(p.getXMin()), b = c.hi(p.getXMax());
			if (!(b > a)) {
				g.dispose();
				return;
			}
			int nPts = 400;
			Curve other = c.fillTo.isEmpty() ? null : m.curve(c.fillTo);
			if (other != null && other != c) {
				double a2 = Math.max(a, other.lo(p.getXMin())), b2 = Math.min(b, other.hi(p.getXMax()));
				GeneralPath band = new GeneralPath();
				List<double[]> lower = new ArrayList<>();
				boolean open = false;
				for (int i = 0; i <= nPts && b2 > a2; i++) {
					double x = a2 + (b2 - a2) * i / nPts, y1 = c.at(x), y2 = other.at(x);
					if (Double.isNaN(y1) || Double.isNaN(y2))
						continue;
					float px = p.xToGraphics(x);
					if (!open) {
						band.moveTo(px, p.yToGraphics(y1));
						open = true;
					} else
						band.lineTo(px, p.yToGraphics(y1));
					lower.add(new double[] { px, p.yToGraphics(y2) });
				}
				for (int i = lower.size() - 1; i >= 0; i--)
					band.lineTo(lower.get(i)[0], lower.get(i)[1]);
				if (open) {
					band.closePath();
					g.setColor(new Color(c.color.getRed(), c.color.getGreen(), c.color.getBlue(), 45));
					g.fill(band);
				}
			}
			GeneralPath path = new GeneralPath();
			boolean pen = false;
			for (int i = 0; i <= nPts; i++) {
				double x = a + (b - a) * i / nPts, y = c.at(x);
				if (Double.isNaN(y)) {
					pen = false;
					continue;
				}
				float px = p.xToGraphics(x), py = p.yToGraphics(y);
				if (pen)
					path.lineTo(px, py);
				else
					path.moveTo(px, py);
				pen = true;
			}
			g.setColor(c.color);
			g.setStroke(stroke(c.style, 1.8f));
			g.draw(path);
			g.dispose();
		}

		// only a pasted table has a range of its own; formulas follow the data
		@Override
		public boolean isMeasured() {
			return c.table && c.tx.length > 1;
		}

		@Override
		public double getXMin() {
			return c.lo(-Double.MAX_VALUE);
		}

		@Override
		public double getXMax() {
			return c.hi(Double.MAX_VALUE);
		}

		@Override
		public double getYMin() {
			double v = Double.MAX_VALUE;
			for (double y : c.ty)
				v = Math.min(v, y);
			return v;
		}

		@Override
		public double getYMax() {
			double v = -Double.MAX_VALUE;
			for (double y : c.ty)
				v = Math.max(v, y);
			return v;
		}
	}

	/** Names and samples of every series and curve, in a box in one corner of the plot. */
	static final class Legend implements org.opensourcephysics.display.Drawable {
		final Model m;

		Legend(Model m) {
			this.m = m;
		}

		@Override
		public void draw(DrawingPanel panel, Graphics g0) {
			if (m.legendCorner >= 4)
				return;
			PlottingPanel p = (PlottingPanel) panel;
			List<Object> items = new ArrayList<>();
			for (Curve c : m.curves)
				if (c.legend)
					items.add(c);
			for (Series s : m.series)
				if (s.legend)
					items.add(s);
			if (items.isEmpty())
				return;
			Graphics2D g = (Graphics2D) g0.create();
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
			StringBuilder all = new StringBuilder();
			for (Object o : items)
				all.append(o instanceof Curve ? ((Curve) o).name : ((Series) o).name);
			Font font = Font.decode(fontSpec(all.toString(), Font.PLAIN, 14));
			g.setFont(font);
			FontMetrics fm = g.getFontMetrics();
			int sample = 30, pad = 10, line = fm.getHeight() + 5, w = 0;
			for (Object o : items)
				w = Math.max(w, fm.stringWidth(o instanceof Curve ? ((Curve) o).name : ((Series) o).name));
			int bw = pad * 3 + sample + w, bh = pad * 2 + line * items.size();
			int left = p.xToPix(p.getXMin()), right = p.xToPix(p.getXMax());
			int top = p.yToPix(p.getYMax()), bottom = p.yToPix(p.getYMin());
			int x0 = m.legendCorner % 2 == 0 ? left + 12 : right - 12 - bw;
			int y0 = m.legendCorner < 2 ? top + 12 : bottom - 12 - bh;
			g.setColor(new Color(255, 255, 255, 230));
			g.fillRect(x0, y0, bw, bh);
			g.setColor(Color.GRAY);
			g.setStroke(new BasicStroke(1f));
			g.drawRect(x0, y0, bw, bh);
			int y = y0 + pad;
			for (Object o : items) {
				int cy = y + line / 2;
				if (o instanceof Curve) {
					Curve c = (Curve) o;
					g.setColor(c.color);
					g.setStroke(stroke(c.style, 1.8f));
					g.draw(new Line2D.Double(x0 + pad, cy, x0 + pad + sample, cy));
					g.setColor(Color.BLACK);
					g.drawString(c.name, x0 + pad * 2 + sample, cy + fm.getAscent() / 2 - 1);
				} else {
					Series s = (Series) o;
					g.setColor(s.color.darker());
					g.setStroke(new BasicStroke(1.2f));
					g.draw(new Line2D.Double(x0 + pad + sample / 2.0, cy - 6, x0 + pad + sample / 2.0, cy + 6));
					marker(g, s.marker, x0 + pad + sample / 2.0, cy, 4, s.color);
					g.setColor(Color.BLACK);
					g.drawString(s.name, x0 + pad * 2 + sample, cy + fm.getAscent() / 2 - 1);
				}
				y += line;
			}
			g.dispose();
		}
	}

	/** x title centred under the tick numbers, y title turned up the left side, both clear of the numbers. */
	static final class AxisTitles implements org.opensourcephysics.display.Drawable {
		final Model m;

		AxisTitles(Model m) {
			this.m = m;
		}

		@Override
		public void draw(DrawingPanel panel, Graphics g0) {
			PlottingPanel p = (PlottingPanel) panel;
			Graphics2D g = (Graphics2D) g0.create();
			g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
			g.setColor(Color.BLACK);
			int left = p.xToPix(p.getXMin()), right = p.xToPix(p.getXMax());
			int top = p.yToPix(p.getYMax()), bottom = p.yToPix(p.getYMin());
			if (!m.xLabel.isEmpty()) {
				g.setFont(Font.decode(fontSpec(m.xLabel, Font.PLAIN, 14)));
				rich(g, m.xLabel, (left + right - rich(g, m.xLabel, 0, 0, false)) / 2, panel.getHeight() - 16, true);
			}
			if (!m.yLabel.isEmpty()) {
				g.setFont(Font.decode(fontSpec(m.yLabel, Font.PLAIN, 14)));
				FontMetrics fm = g.getFontMetrics();
				g.translate(14 + fm.getAscent(), (top + bottom + rich(g, m.yLabel, 0, 0, false)) / 2);
				g.rotate(-Math.PI / 2);
				rich(g, m.yLabel, 0, 0, true);
			}
			g.dispose();
		}
	}

	/**
	 * Draws (or only measures) text where _x / ^x, or _{...} / ^{...}, are sub- and superscripts,
	 * e.g. "ω_max (rad/s)", "x^{2}". Returns the width.
	 */
	static int rich(Graphics2D g, String text, int x, int y, boolean draw) {
		Font base = g.getFont(), small = base.deriveFont(base.getSize2D() * 0.72f);
		int i = 0, cx = x;
		while (i < text.length()) {
			char c = text.charAt(i);
			if ((c == '_' || c == '^') && i + 1 < text.length()) {
				int end;
				String part;
				if (text.charAt(i + 1) == '{' && text.indexOf('}', i) > 0) {
					end = text.indexOf('}', i) + 1;
					part = text.substring(i + 2, end - 1);
				} else {
					end = i + 1;
					while (end < text.length() && Character.isLetterOrDigit(text.charAt(end)))
						end++;
					part = text.substring(i + 1, end);
				}
				g.setFont(small);
				int dy = c == '_' ? Math.round(base.getSize2D() * 0.25f) : -Math.round(base.getSize2D() * 0.4f);
				if (draw)
					g.drawString(part, cx, y + dy);
				cx += g.getFontMetrics().stringWidth(part);
				g.setFont(base);
				i = end;
				continue;
			}
			int next = i;
			while (next < text.length() && text.charAt(next) != '_' && text.charAt(next) != '^')
				next++;
			if (next == i)
				next++;
			String part = text.substring(i, next);
			if (draw)
				g.drawString(part, cx, y);
			cx += g.getFontMetrics().stringWidth(part);
			i = next;
		}
		return cx - x;
	}

	/** Puts the model's drawables, labels and axis limits on the plot. */
	static void build(Plot plot, Model m) {
		plot.clear();
		plot.setTitle(m.title, fontSpec(m.title, Font.BOLD, 15));
		// axis titles are drawn by AxisTitles, at a set distance from the tick numbers
		plot.setXLabel("");
		plot.setYLabel("");
		double x0 = parseDouble(m.xMin), x1 = parseDouble(m.xMax), y0 = parseDouble(m.yMin), y1 = parseDouble(m.yMax);
		boolean fixX = !Double.isNaN(x0) && !Double.isNaN(x1) && x1 > x0;
		boolean fixY = !Double.isNaN(y0) && !Double.isNaN(y1) && y1 > y0;
		plot.setAutoscaleX(!fixX);
		plot.setAutoscaleY(!fixY);
		if (fixX)
			plot.setPreferredMinMaxX(x0, x1);
		if (fixY)
			plot.setPreferredMinMaxY(y0, y1);
		for (Curve c : m.curves)
			plot.addDrawable(new CurveDrawable(c, m));
		for (Series s : m.series)
			plot.addDrawable(new SeriesDrawable(s));
		plot.titles = new AxisTitles(m);
		plot.addDrawable(new Legend(m));
		plot.repaint();
	}

	static final String[] THAI_FONTS = { "Tahoma", "Leelawadee UI", "Dialog" };

	/** A Font.decode spec whose font can draw the text: Tracker's default plot font has no Thai glyphs. */
	static String fontSpec(String text, int style, int size) {
		String face = "Dialog";
		for (String f : THAI_FONTS) {
			Font font = new Font(f, style, size);
			if (font.getFamily().equals(f) && font.canDisplayUpTo(text) == -1) {
				face = f;
				break;
			}
		}
		return face + "-" + (style == Font.BOLD ? "BOLD" : "PLAIN") + "-" + size;
	}

	// ---------------------------------------------------------------- parsing helpers

	/** Rows of numbers from pasted text: tabs, commas, semicolons or spaces; non-numeric lines are skipped. */
	static List<double[]> numericRows(String text) {
		List<double[]> rows = new ArrayList<>();
		for (String line : text.split("\\R")) {
			String t = line.strip();
			if (t.isEmpty())
				continue;
			String[] cells = t.split(t.contains("\t") ? "\t" : t.contains(";") ? ";" : t.contains(",") ? "," : "\\s+");
			List<Double> vals = new ArrayList<>();
			boolean ok = true;
			for (String c : cells) {
				String v = c.strip();
				if (v.isEmpty())
					continue;
				double d = parseDouble(v.replace('−', '-'));
				if (Double.isNaN(d)) {
					ok = false;
					break;
				}
				vals.add(d);
			}
			if (ok && !vals.isEmpty())
				rows.add(vals.stream().mapToDouble(Double::doubleValue).toArray());
		}
		return rows;
	}

	static double parseDouble(String s) {
		try {
			return s == null || s.isBlank() ? Double.NaN : Double.parseDouble(s.strip());
		} catch (NumberFormatException e) {
			return Double.NaN;
		}
	}

	static int parseInt(String s, int dflt) {
		try {
			return Integer.parseInt(s.strip());
		} catch (Exception e) {
			return dflt;
		}
	}

	static String hex(Color c) {
		return String.format("#%02X%02X%02X", c.getRed(), c.getGreen(), c.getBlue());
	}

	static Color color(String s, Color dflt) {
		try {
			return Color.decode(s);
		} catch (Exception e) {
			return dflt;
		}
	}

	/** x as typed: no trailing zeros (10, 0.25), at most 6 decimals. */
	static String fmtX(double v) {
		if (!Double.isFinite(v))
			return "";
		return new java.math.BigDecimal(v).setScale(6, java.math.RoundingMode.HALF_UP).stripTrailingZeros()
				.toPlainString();
	}

	static String fmt(double v) {
		if (!Double.isFinite(v))
			return "";
		double a = Math.abs(v);
		String f = a == 0 || a >= 100 ? "%.1f" : a >= 1 ? "%.3f" : "%.4f";
		return String.format(Locale.ROOT, f, v);
	}

	// ---------------------------------------------------------------- window

	private static LabPlot instance;

	final Model m = new Model();
	final Plot plot = new Plot();
	final JFrame frame = new JFrame("Lab Plot");
	private final Timer rebuild = new Timer(250, (e) -> refresh());
	private boolean loading;

	// series editor
	final DefaultListModel<String> seriesNames = new DefaultListModel<>();
	final JList<String> seriesList = new JList<>(seriesNames);
	final JTextField sName = new JTextField();
	final JComboBox<String> sMode = new JComboBox<>(MODES), sMarker = new JComboBox<>(MARKERS);
	final JButton sColor = new JButton(" ");
	final JCheckBox sLegend = new JCheckBox("in legend", true);
	final JTextArea sData = new JTextArea(10, 24);
	final JLabel sInfo = new JLabel(" ");
	// curve editor
	final DefaultListModel<String> curveNames = new DefaultListModel<>();
	final JList<String> curveList = new JList<>(curveNames);
	final JTextField cName = new JTextField(), cExpr = new JTextField(), cFrom = new JTextField(5),
			cTo = new JTextField(5);
	final JComboBox<String> cType = new JComboBox<>(new String[] { "Formula y = f(x)", "Table x, y" }),
			cStyle = new JComboBox<>(STYLES), cFill = new JComboBox<>();
	final JButton cColor = new JButton(" ");
	final JCheckBox cLegend = new JCheckBox("in legend", true);
	final JTextArea cData = new JTextArea(8, 24);
	final JLabel cInfo = new JLabel(" ");
	// axes
	final JTextField aTitle = new JTextField(), aX = new JTextField(), aY = new JTextField(),
			aXMin = new JTextField(5), aXMax = new JTextField(5), aYMin = new JTextField(5), aYMax = new JTextField(5);
	final JComboBox<String> aLegend = new JComboBox<>(CORNERS);
	// table
	final JComboBox<String> tSeries = new JComboBox<>(), tCurve = new JComboBox<>();
	final DefaultTableModel tModel = new DefaultTableModel(
			new String[] { "x", "n", "mean", "S.D.", "Theory", "%error" }, 0) {
		@Override
		public boolean isCellEditable(int r, int c) {
			return false;
		}
	};
	final JLabel tInfo = new JLabel(" ");

	/** Opens the Lab Plot window (one per Tracker session). */
	public static void show(Component parent) {
		if (instance == null)
			instance = new LabPlot();
		instance.frame.setLocationRelativeTo(parent);
		instance.frame.setVisible(true);
		instance.frame.toFront();
	}

	private LabPlot() {
		rebuild.setRepeats(false);
		Series s = new Series();
		s.text = "x\trun 1\trun 2\trun 3\n1\t2.1\t1.9\t2.0\n2\t3.9\t4.2\t4.0\n3\t6.1\t5.8\t6.0\n";
		m.series.add(s);
		Curve c = new Curve();
		c.expr = "2*x";
		m.curves.add(c);
		m.xLabel = "x";
		m.yLabel = "y";
		m.parseAll();

		JTabbedPane tabs = new JTabbedPane();
		tabs.addTab("Data", seriesTab());
		tabs.addTab("Theory", curveTab());
		tabs.addTab("Axes", axesTab());
		tabs.addTab("Table", tableTab());
		tabs.addChangeListener((e) -> refreshTable());

		JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT));
		buttons.add(button("Open...", (e) -> open()));
		buttons.add(button("Save...", (e) -> save()));
		buttons.add(button("Save PNG...", (e) -> savePng()));
		buttons.add(button("Copy image", (e) -> copyImage()));

		JPanel right = new JPanel(new BorderLayout());
		right.add(tabs, BorderLayout.CENTER);
		right.add(buttons, BorderLayout.SOUTH);
		plot.setPreferredSize(new Dimension(640, 480));
		JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, plot, right);
		split.setResizeWeight(1);
		frame.getContentPane().add(split);
		frame.setDefaultCloseOperation(JFrame.HIDE_ON_CLOSE);
		useThaiFont(frame.getContentPane());
		frame.pack();
		loadIntoEditors();
	}

	/** Labels, lists and text boxes in a font with Thai glyphs, whatever the JRE's default font is. */
	private static void useThaiFont(Component c) {
		Font base = c.getFont();
		if (base != null && base.canDisplayUpTo("ก") != -1)
			c.setFont(Font.decode(fontSpec("กx", base.getStyle(), Math.max(13, base.getSize()))));
		if (c instanceof JTabbedPane) {
			JTabbedPane t = (JTabbedPane) c;
			for (int i = 0; i < t.getTabCount(); i++)
				useThaiFont(t.getComponentAt(i));
		}
		if (c instanceof java.awt.Container && !(c instanceof PlottingPanel))
			for (Component k : ((java.awt.Container) c).getComponents())
				useThaiFont(k);
	}

	static JButton button(String text, java.awt.event.ActionListener a) {
		JButton b = new JButton(text);
		b.addActionListener(a);
		return b;
	}

	private void changed() {
		if (!loading)
			rebuild.restart();
	}

	private DocumentListener onEdit(Runnable r) {
		return new DocumentListener() {
			@Override
			public void insertUpdate(DocumentEvent e) {
				r.run();
			}

			@Override
			public void removeUpdate(DocumentEvent e) {
				r.run();
			}

			@Override
			public void changedUpdate(DocumentEvent e) {
				r.run();
			}
		};
	}

	private static JPanel form(Object... rows) {
		JPanel p = new JPanel(new GridBagLayout());
		GridBagConstraints g = new GridBagConstraints();
		g.insets = new Insets(4, 6, 4, 6);
		g.anchor = GridBagConstraints.WEST;
		for (int i = 0; i < rows.length; i += 2) {
			g.gridy = i / 2;
			g.gridx = 0;
			g.weightx = 0;
			g.fill = GridBagConstraints.NONE;
			p.add(new JLabel((String) rows[i]), g);
			g.gridx = 1;
			g.weightx = 1;
			g.fill = GridBagConstraints.HORIZONTAL;
			p.add((Component) rows[i + 1], g);
		}
		return p;
	}

	private static JPanel row(Component... cs) {
		JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
		for (Component c : cs)
			p.add(c);
		return p;
	}

	private JPanel listPanel(JList<String> list, Runnable add, Runnable remove) {
		list.setVisibleRowCount(4);
		JPanel p = new JPanel(new BorderLayout());
		p.add(new JScrollPane(list), BorderLayout.CENTER);
		p.add(row(button("Add", (e) -> add.run()), button("Remove", (e) -> remove.run())), BorderLayout.SOUTH);
		return p;
	}

	// ---- series tab
	private Series selSeries() {
		int i = seriesList.getSelectedIndex();
		return i < 0 || i >= m.series.size() ? null : m.series.get(i);
	}

	private JPanel seriesTab() {
		JPanel p = new JPanel(new BorderLayout(0, 8));
		p.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
		p.add(listPanel(seriesList, () -> {
			Series s = new Series();
			s.name = "Data " + (m.series.size() + 1);
			s.color = SERIES_COLORS[m.series.size() % SERIES_COLORS.length];
			s.marker = m.series.size() % MARKERS.length;
			m.series.add(s);
			seriesNames.addElement(s.name);
			seriesList.setSelectedIndex(m.series.size() - 1);
			changed();
		}, () -> {
			int i = seriesList.getSelectedIndex();
			if (i >= 0) {
				m.series.remove(i);
				seriesNames.remove(i);
				seriesList.setSelectedIndex(Math.min(i, m.series.size() - 1));
				changed();
			}
		}), BorderLayout.NORTH);
		sData.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
		JPanel ed = new JPanel(new BorderLayout(0, 8));
		ed.add(form("Name", sName, "Columns", sMode, "Marker", row(sMarker, sColor, sLegend)), BorderLayout.NORTH);
		ed.add(new JScrollPane(sData), BorderLayout.CENTER);
		JPanel south = new JPanel(new BorderLayout());
		south.add(row(button("Paste", (e) -> paste(sData)), button("Open CSV...", (e) -> openCsv(sData))),
				BorderLayout.NORTH);
		south.add(sInfo, BorderLayout.SOUTH);
		ed.add(south, BorderLayout.SOUTH);
		p.add(ed, BorderLayout.CENTER);

		seriesList.addListSelectionListener((e) -> showSeries());
		sName.getDocument().addDocumentListener(onEdit(() -> {
			Series s = selSeries();
			if (s != null && !loading) {
				s.name = sName.getText();
				seriesNames.set(seriesList.getSelectedIndex(), s.name);
				changed();
			}
		}));
		sData.getDocument().addDocumentListener(onEdit(() -> {
			Series s = selSeries();
			if (s != null && !loading) {
				s.text = sData.getText();
				changed();
			}
		}));
		sMode.addActionListener((e) -> {
			Series s = selSeries();
			if (s != null && !loading) {
				s.mode = sMode.getSelectedIndex();
				changed();
			}
		});
		sMarker.addActionListener((e) -> {
			Series s = selSeries();
			if (s != null && !loading) {
				s.marker = sMarker.getSelectedIndex();
				changed();
			}
		});
		sLegend.addActionListener((e) -> {
			Series s = selSeries();
			if (s != null) {
				s.legend = sLegend.isSelected();
				changed();
			}
		});
		sColor.addActionListener((e) -> {
			Series s = selSeries();
			if (s != null) {
				Color c = JColorChooser.showDialog(frame, "Marker colour", s.color);
				if (c != null) {
					s.color = c;
					sColor.setBackground(c);
					changed();
				}
			}
		});
		return p;
	}

	private void showSeries() {
		Series s = selSeries();
		boolean was = loading;
		loading = true;
		sName.setText(s == null ? "" : s.name);
		sData.setText(s == null ? "" : s.text);
		sData.setCaretPosition(0);
		sMode.setSelectedIndex(s == null ? 0 : s.mode);
		sMarker.setSelectedIndex(s == null ? 0 : s.marker);
		sLegend.setSelected(s == null || s.legend);
		sColor.setBackground(s == null ? null : s.color);
		loading = was;
		updateInfo();
	}

	// ---- curve tab
	private Curve selCurve() {
		int i = curveList.getSelectedIndex();
		return i < 0 || i >= m.curves.size() ? null : m.curves.get(i);
	}

	private JPanel curveTab() {
		JPanel p = new JPanel(new BorderLayout(0, 8));
		p.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
		p.add(listPanel(curveList, () -> {
			Curve c = new Curve();
			c.name = "Theory " + (m.curves.size() + 1);
			m.curves.add(c);
			curveNames.addElement(c.name);
			curveList.setSelectedIndex(m.curves.size() - 1);
			changed();
		}, () -> {
			int i = curveList.getSelectedIndex();
			if (i >= 0) {
				String gone = m.curves.remove(i).name;
				for (Curve c : m.curves)
					if (c.fillTo.equals(gone))
						c.fillTo = "";
				curveNames.remove(i);
				curveList.setSelectedIndex(Math.min(i, m.curves.size() - 1));
				changed();
			}
		}), BorderLayout.NORTH);
		cData.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
		cExpr.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
		JPanel ed = new JPanel(new BorderLayout(0, 8));
		ed.add(form("Name", cName, "Type", cType, "Formula in x", cExpr, "x range", row(cFrom, new JLabel("to"), cTo),
				"Line", row(cStyle, cColor, cLegend), "Shade to", cFill), BorderLayout.NORTH);
		ed.add(new JScrollPane(cData), BorderLayout.CENTER);
		JPanel south = new JPanel(new BorderLayout());
		south.add(row(button("Paste", (e) -> paste(cData)), button("Open CSV...", (e) -> openCsv(cData))),
				BorderLayout.NORTH);
		JLabel help = new JLabel("<html>Functions: sin cos tan sqrt exp ln log abs, constant pi, power ^<br>"
				+ "Degrees to radians: sin(x*pi/180)</html>");
		help.setForeground(Color.DARK_GRAY);
		south.add(help, BorderLayout.CENTER);
		south.add(cInfo, BorderLayout.SOUTH);
		ed.add(south, BorderLayout.SOUTH);
		p.add(ed, BorderLayout.CENTER);

		curveList.addListSelectionListener((e) -> showCurve());
		cName.getDocument().addDocumentListener(onEdit(() -> {
			Curve c = selCurve();
			if (c != null && !loading) {
				String old = c.name;
				c.name = cName.getText();
				for (Curve o : m.curves)
					if (o.fillTo.equals(old))
						o.fillTo = c.name;
				curveNames.set(curveList.getSelectedIndex(), c.name);
				changed();
			}
		}));
		cExpr.getDocument().addDocumentListener(onEdit(() -> {
			Curve c = selCurve();
			if (c != null && !loading) {
				c.expr = cExpr.getText();
				changed();
			}
		}));
		cData.getDocument().addDocumentListener(onEdit(() -> {
			Curve c = selCurve();
			if (c != null && !loading) {
				c.text = cData.getText();
				changed();
			}
		}));
		DocumentListener range = onEdit(() -> {
			Curve c = selCurve();
			if (c != null && !loading) {
				c.from = parseDouble(cFrom.getText());
				c.to = parseDouble(cTo.getText());
				changed();
			}
		});
		cFrom.getDocument().addDocumentListener(range);
		cTo.getDocument().addDocumentListener(range);
		cType.addActionListener((e) -> {
			Curve c = selCurve();
			if (c != null && !loading) {
				c.table = cType.getSelectedIndex() == 1;
				enableCurveFields(c);
				changed();
			}
		});
		cStyle.addActionListener((e) -> {
			Curve c = selCurve();
			if (c != null && !loading) {
				c.style = cStyle.getSelectedIndex();
				changed();
			}
		});
		cFill.addActionListener((e) -> {
			Curve c = selCurve();
			if (c != null && !loading) {
				Object v = cFill.getSelectedItem();
				c.fillTo = v == null || cFill.getSelectedIndex() == 0 ? "" : v.toString();
				changed();
			}
		});
		cLegend.addActionListener((e) -> {
			Curve c = selCurve();
			if (c != null) {
				c.legend = cLegend.isSelected();
				changed();
			}
		});
		cColor.addActionListener((e) -> {
			Curve c = selCurve();
			if (c != null) {
				Color col = JColorChooser.showDialog(frame, "Line colour", c.color);
				if (col != null) {
					c.color = col;
					cColor.setBackground(col);
					changed();
				}
			}
		});
		return p;
	}

	private void enableCurveFields(Curve c) {
		cExpr.setEnabled(c != null && !c.table);
		cData.setEnabled(c != null && c.table);
	}

	private void showCurve() {
		Curve c = selCurve();
		boolean was = loading;
		loading = true;
		cName.setText(c == null ? "" : c.name);
		cExpr.setText(c == null ? "" : c.expr);
		cData.setText(c == null ? "" : c.text);
		cData.setCaretPosition(0);
		cType.setSelectedIndex(c != null && c.table ? 1 : 0);
		cStyle.setSelectedIndex(c == null ? 0 : c.style);
		cFrom.setText(c == null || Double.isNaN(c.from) ? "" : fmt(c.from));
		cTo.setText(c == null || Double.isNaN(c.to) ? "" : fmt(c.to));
		cLegend.setSelected(c == null || c.legend);
		cColor.setBackground(c == null ? null : c.color);
		cFill.removeAllItems();
		cFill.addItem("(none)");
		for (Curve o : m.curves)
			if (o != c)
				cFill.addItem(o.name);
		cFill.setSelectedItem(c == null || c.fillTo.isEmpty() ? "(none)" : c.fillTo);
		enableCurveFields(c);
		loading = was;
		updateInfo();
	}

	// ---- axes tab
	private JPanel axesTab() {
		JPanel p = new JPanel(new BorderLayout());
		p.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
		p.add(form("Title", aTitle, "x label", aX, "y label", aY, "x range",
				row(aXMin, new JLabel("to"), aXMax), "y range", row(aYMin, new JLabel("to"), aYMax),
				"Legend", aLegend), BorderLayout.NORTH);
		JLabel help = new JLabel("<html>Leave a range empty to fit it to the data.<br>"
				+ "Labels take TeX Greek letters, e.g. $\\omega$ (rad/s)</html>");
		help.setForeground(Color.DARK_GRAY);
		p.add(help, BorderLayout.CENTER);
		DocumentListener l = onEdit(() -> {
			if (loading)
				return;
			m.title = aTitle.getText();
			m.xLabel = aX.getText();
			m.yLabel = aY.getText();
			m.xMin = aXMin.getText();
			m.xMax = aXMax.getText();
			m.yMin = aYMin.getText();
			m.yMax = aYMax.getText();
			changed();
		});
		for (JTextField f : new JTextField[] { aTitle, aX, aY, aXMin, aXMax, aYMin, aYMax })
			f.getDocument().addDocumentListener(l);
		aLegend.addActionListener((e) -> {
			if (!loading) {
				m.legendCorner = aLegend.getSelectedIndex();
				changed();
			}
		});
		return p;
	}

	// ---- table tab
	private JPanel tableTab() {
		JPanel p = new JPanel(new BorderLayout(0, 8));
		p.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
		p.add(form("Data set", tSeries, "Compare with", tCurve), BorderLayout.NORTH);
		JTable t = new JTable(tModel);
		t.getTableHeader().setFont(Font.decode(fontSpec("กx", Font.BOLD, 13)));
		p.add(new JScrollPane(t), BorderLayout.CENTER);
		JPanel south = new JPanel(new BorderLayout());
		south.add(tInfo, BorderLayout.NORTH);
		south.add(row(button("Copy table", (e) -> copyTable())), BorderLayout.SOUTH);
		p.add(south, BorderLayout.SOUTH);
		tSeries.addActionListener((e) -> {
			if (!loading)
				refreshTable();
		});
		tCurve.addActionListener((e) -> {
			if (!loading)
				refreshTable();
		});
		return p;
	}

	private void refreshTable() {
		boolean was = loading;
		loading = true;
		Object s0 = tSeries.getSelectedItem(), c0 = tCurve.getSelectedItem();
		tSeries.removeAllItems();
		for (Series s : m.series)
			tSeries.addItem(s.name);
		tCurve.removeAllItems();
		tCurve.addItem("(none)");
		for (Curve c : m.curves)
			tCurve.addItem(c.name);
		if (s0 != null)
			tSeries.setSelectedItem(s0);
		if (c0 != null)
			tCurve.setSelectedItem(c0);
		loading = was;
		tModel.setRowCount(0);
		int si = tSeries.getSelectedIndex();
		if (si < 0 || si >= m.series.size())
			return;
		Series s = m.series.get(si);
		Curve c = tCurve.getSelectedIndex() > 0 ? m.curves.get(tCurve.getSelectedIndex() - 1) : null;
		double sum = 0;
		int cnt = 0;
		for (int i = 0; i < s.x.length; i++) {
			double th = c == null ? Double.NaN : c.at(s.x[i]);
			double err = Double.isFinite(th) && th != 0 ? Math.abs(s.y[i] - th) / Math.abs(th) * 100 : Double.NaN;
			if (Double.isFinite(err)) {
				sum += err;
				cnt++;
			}
			tModel.addRow(new Object[] { fmtX(s.x[i]), s.n[i], fmt(s.y[i]), s.n[i] > 1 || s.dy[i] > 0 ? fmt(s.dy[i]) : "",
					fmt(th), Double.isFinite(err) ? String.format(Locale.ROOT, "%.1f", err) : "" });
		}
		tInfo.setText(cnt > 0 ? String.format(Locale.ROOT, "Mean error %.1f %%", sum / cnt) : " ");
	}

	private void copyTable() {
		StringBuilder b = new StringBuilder();
		for (int c = 0; c < tModel.getColumnCount(); c++)
			b.append(c > 0 ? "\t" : "").append(tModel.getColumnName(c));
		b.append('\n');
		for (int r = 0; r < tModel.getRowCount(); r++) {
			for (int c = 0; c < tModel.getColumnCount(); c++)
				b.append(c > 0 ? "\t" : "").append(tModel.getValueAt(r, c));
			b.append('\n');
		}
		Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(b.toString()), null);
	}

	// ---- shared
	private void refresh() {
		m.parseAll();
		build(plot, m);
		updateInfo();
		refreshTable();
	}

	private void updateInfo() {
		Series s = selSeries();
		if (s != null) {
			s.parse();
			sInfo.setText(s.error != null ? s.error
					: s.x.length + " points" + (s.x.length > 0 && s.n[0] > 1 ? ", " + s.n[0] + " runs (mean ± S.D.)" : ""));
			sInfo.setForeground(s.error != null ? Color.RED : Color.DARK_GRAY);
		}
		Curve c = selCurve();
		if (c != null) {
			c.parse();
			cInfo.setText(c.error != null ? c.error : c.table ? c.tx.length + " rows" : "Formula OK");
			cInfo.setForeground(c.error != null ? Color.RED : Color.DARK_GRAY);
		}
	}

	private void loadIntoEditors() {
		loading = true;
		seriesNames.clear();
		m.series.forEach((s) -> seriesNames.addElement(s.name));
		curveNames.clear();
		m.curves.forEach((c) -> curveNames.addElement(c.name));
		aTitle.setText(m.title);
		aX.setText(m.xLabel);
		aY.setText(m.yLabel);
		aXMin.setText(m.xMin);
		aXMax.setText(m.xMax);
		aYMin.setText(m.yMin);
		aYMax.setText(m.yMax);
		aLegend.setSelectedIndex(m.legendCorner);
		loading = false;
		seriesList.setSelectedIndex(m.series.isEmpty() ? -1 : 0);
		curveList.setSelectedIndex(m.curves.isEmpty() ? -1 : 0);
		refresh();
	}

	private void paste(JTextArea area) {
		try {
			Clipboard cb = Toolkit.getDefaultToolkit().getSystemClipboard();
			Transferable t = cb.getContents(null);
			if (t != null && t.isDataFlavorSupported(DataFlavor.stringFlavor))
				area.setText((String) t.getTransferData(DataFlavor.stringFlavor));
		} catch (Exception e) {
			JOptionPane.showMessageDialog(frame, "Could not paste: " + e.getMessage());
		}
	}

	private File lastDir;

	private File choose(boolean saving, String desc, String... ext) {
		JFileChooser fc = new JFileChooser(lastDir);
		fc.setFileFilter(new FileNameExtensionFilter(desc, ext));
		int r = saving ? fc.showSaveDialog(frame) : fc.showOpenDialog(frame);
		if (r != JFileChooser.APPROVE_OPTION)
			return null;
		File f = fc.getSelectedFile();
		lastDir = f.getParentFile();
		if (saving && !f.getName().toLowerCase(Locale.ROOT).endsWith("." + ext[0]))
			f = new File(f.getParentFile(), f.getName() + "." + ext[0]);
		if (saving && f.exists() && JOptionPane.showConfirmDialog(frame, f.getName() + " already exists. Replace it?",
				"Lab Plot", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION)
			return null;
		return f;
	}

	private void openCsv(JTextArea area) {
		File f = choose(false, "Data table (csv, txt, tsv)", "csv", "txt", "tsv");
		if (f == null)
			return;
		try {
			area.setText(Files.readString(f.toPath(), StandardCharsets.UTF_8));
		} catch (IOException e) {
			JOptionPane.showMessageDialog(frame, "Could not open: " + e.getMessage());
		}
	}

	private void open() {
		File f = choose(false, "Lab Plot (labplot)", "labplot");
		if (f != null)
			load(f);
	}

	private void load(File f) {
		try {
			Model n = Model.load(f);
			m.series.clear();
			m.series.addAll(n.series);
			m.curves.clear();
			m.curves.addAll(n.curves);
			m.title = n.title;
			m.xLabel = n.xLabel;
			m.yLabel = n.yLabel;
			m.xMin = n.xMin;
			m.xMax = n.xMax;
			m.yMin = n.yMin;
			m.yMax = n.yMax;
			m.legendCorner = n.legendCorner;
			frame.setTitle("Lab Plot — " + f.getName());
			loadIntoEditors();
		} catch (IOException e) {
			JOptionPane.showMessageDialog(frame, "Could not open: " + e.getMessage());
		}
	}

	private void save() {
		File f = choose(true, "Lab Plot (labplot)", "labplot");
		if (f == null)
			return;
		try {
			m.save(f);
			frame.setTitle("Lab Plot — " + f.getName());
		} catch (IOException e) {
			JOptionPane.showMessageDialog(frame, "Could not save: " + e.getMessage());
		}
	}

	private void savePng() {
		String[] scales = { "3× (slides)", "2×", "1× (screen size)", "4× (print)" };
		Object pick = JOptionPane.showInputDialog(frame, "Resolution", "Save PNG", JOptionPane.PLAIN_MESSAGE, null,
				scales, scales[0]);
		if (pick == null)
			return;
		double scale = new double[] { 3, 2, 1, 4 }[List.of(scales).indexOf(pick)];
		File f = choose(true, "PNG image", "png");
		if (f == null)
			return;
		try {
			ImageIO.write(plot.export(scale), "png", f);
		} catch (IOException e) {
			JOptionPane.showMessageDialog(frame, "Could not save: " + e.getMessage());
		}
	}

	private void copyImage() {
		BufferedImage im = plot.export(2);
		Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new Transferable() {
			@Override
			public DataFlavor[] getTransferDataFlavors() {
				return new DataFlavor[] { DataFlavor.imageFlavor };
			}

			@Override
			public boolean isDataFlavorSupported(DataFlavor f) {
				return DataFlavor.imageFlavor.equals(f);
			}

			@Override
			public Object getTransferData(DataFlavor f) {
				return (Image) im;
			}
		}, null);
	}

	// ---------------------------------------------------------------- headless export

	/** in.labplot out.png [width height scale]: renders a saved plot without opening a window. */
	public static void main(String[] args) throws Exception {
		if (args.length >= 1 && args[0].equals("--window")) { // the window on its own: --window [file.labplot]
			SwingUtilities.invokeLater(() -> {
				show(null);
				instance.frame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
				if (args.length > 1)
					instance.load(new File(args[1]));
			});
			return;
		}
		if (args.length < 2) {
			System.err.println("usage: LabPlot in.labplot out.png [width height scale]");
			System.exit(2);
		}
		Model m = Model.load(new File(args[0]));
		int w = args.length > 2 ? Integer.parseInt(args[2]) : 640, h = args.length > 3 ? Integer.parseInt(args[3]) : 480;
		double scale = args.length > 4 ? Double.parseDouble(args[4]) : 3;
		// DrawingPanel paints only while showing, so the plot goes in a window placed off-screen
		Plot plot = new Plot();
		JFrame f = new JFrame();
		SwingUtilities.invokeAndWait(() -> {
			plot.setPreferredSize(new Dimension(w, h));
			f.setUndecorated(true);
			f.getContentPane().add(plot);
			f.pack();
			f.setLocation(-4 * w, -4 * h);
			f.setVisible(true);
			build(plot, m);
		});
		Thread.sleep(500);
		BufferedImage[] out = new BufferedImage[1];
		SwingUtilities.invokeAndWait(() -> {
			plot.render();
			out[0] = plot.export(scale);
			f.dispose();
		});
		ImageIO.write(out[0], "png", new File(args[1]));
		for (Series s : m.series)
			if (s.error != null)
				System.err.println(s.name + ": " + s.error);
		for (Curve c : m.curves)
			if (c.error != null)
				System.err.println(c.name + ": " + c.error);
		System.exit(0);
	}
}
