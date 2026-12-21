
package com.siliconroute.ui;

import java.awt.*;
import java.util.ArrayList;
import javax.swing.*;

import com.siliconroute.model.ChipComponent;
import com.siliconroute.model.Net;
import com.siliconroute.analysis.NetlistAnalyzer;
import com.siliconroute.analysis.CongestionAnalyzer;
import com.siliconroute.routing.AStarRouter;

public class ChipVisualizer extends JPanel {

	private int chipWidth;
	private int chipHeight;

	private ArrayList<ChipComponent> components;

	private final int SCALE = 5;
	private final int MARGIN = 30;

	private boolean showHeatmap = true;

	// Constructor
	public ChipVisualizer(int chipWidth, int chipHeight, ArrayList<ChipComponent> components) {

		this.chipWidth = chipWidth;
		this.chipHeight = chipHeight;
		this.components = components;

		setBackground(new Color(15, 23, 42));

		setPreferredSize(new Dimension(chipWidth * SCALE + 2 * MARGIN, chipHeight * SCALE + 2 * MARGIN + 35));
	}

	// Enable or disable congestion heatmap
	public void setShowHeatmap(boolean showHeatmap) {

		this.showHeatmap = showHeatmap;

		repaint();
	}

	// Return colour based on congestion level
	private Color getCongestionColor(int value) {

		if (value == 1) {

			return new Color(34, 197, 94, 200);

		} else if (value == 2) {

			return new Color(250, 204, 21, 220);

		} else if (value == 3) {

			return new Color(249, 115, 22, 230);

		} else if (value >= 4) {

			return new Color(239, 68, 68, 240);
		}

		return new Color(0, 0, 0, 0);
	}

	// Draw the complete chip
	@Override
	protected void paintComponent(Graphics g) {

		super.paintComponent(g);

		Graphics2D g2 = (Graphics2D) g.create();

		g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

		int displayWidth = chipWidth * SCALE;
		int displayHeight = chipHeight * SCALE;

		// Chip background
		g2.setColor(new Color(30, 41, 59));

		g2.fillRect(MARGIN, MARGIN, displayWidth, displayHeight);

		// Draw grid lines
		g2.setColor(new Color(51, 65, 85));

		for (int x = 0; x <= chipWidth; x += 10) {

			g2.drawLine(MARGIN + x * SCALE, MARGIN, MARGIN + x * SCALE, MARGIN + displayHeight);
		}

		for (int y = 0; y <= chipHeight; y += 10) {

			g2.drawLine(MARGIN, MARGIN + y * SCALE, MARGIN + displayWidth, MARGIN + y * SCALE);
		}

		// Component colours
		Color[] colors = { new Color(37, 99, 235), new Color(139, 92, 246), new Color(13, 148, 136),
				new Color(217, 119, 6) };

		// Draw hardware components
		for (int i = 0; i < components.size(); i++) {

			ChipComponent c = components.get(i);

			int x = MARGIN + c.getX() * SCALE;
			int y = MARGIN + c.getY() * SCALE;

			int width = c.getWidth() * SCALE;
			int height = c.getHeight() * SCALE;

			g2.setColor(colors[i % colors.length]);

			g2.fillRect(x, y, width, height);

			// Component border
			g2.setColor(Color.WHITE);

			g2.drawRect(x, y, width, height);
		}

		// Calculate and draw congestion heatmap
		if (showHeatmap) {

			int[][] congestion = CongestionAnalyzer.calculateCongestion(chipWidth, chipHeight, components);

			for (int x = 0; x < chipWidth; x++) {

				for (int y = 0; y < chipHeight; y++) {

					int value = congestion[x][y];

					if (value > 0) {

						g2.setColor(getCongestionColor(value));

						g2.fillRect(MARGIN + x * SCALE, MARGIN + y * SCALE, SCALE, SCALE);
					}
				}
			}
		}

		// Create electrical connections
		ArrayList<Net> nets = NetlistAnalyzer.createNetlist(components);

		// Routing wire colour
		g2.setColor(new Color(187, 247, 208));

		g2.setStroke(new BasicStroke(1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));

		// Draw A* routing paths
		for (Net net : nets) {

			ArrayList<Point> path = AStarRouter.route(net, chipWidth, chipHeight, components);

			for (int i = 0; i < path.size() - 1; i++) {

				Point a = path.get(i);
				Point b = path.get(i + 1);

				int x1 = MARGIN + a.x * SCALE;
				int y1 = MARGIN + a.y * SCALE;

				int x2 = MARGIN + b.x * SCALE;
				int y2 = MARGIN + b.y * SCALE;

				g2.drawLine(x1, y1, x2, y2);
			}
		}

		// Restore normal drawing style
		g2.setStroke(new BasicStroke(1.0f));

		// Draw component names above the heatmap
		for (ChipComponent c : components) {

			int x = MARGIN + c.getX() * SCALE;
			int y = MARGIN + c.getY() * SCALE;

			g2.setColor(Color.WHITE);

			g2.setFont(new Font("SansSerif", Font.BOLD, 12));

			g2.drawString(c.getName(), x + 8, y + 20);

			g2.setFont(new Font("SansSerif", Font.PLAIN, 11));

			g2.drawString(c.getWidth() + " x " + c.getHeight(), x + 8, y + 38);
		}

		// Chip boundary
		g2.setColor(Color.WHITE);

		g2.drawRect(MARGIN, MARGIN, displayWidth, displayHeight);

		// Draw heatmap legend
		if (showHeatmap) {

			drawHeatmapLegend(g2, MARGIN + displayHeight + 25);
		}

		g2.dispose();
	}

	// Draw congestion colour legend
	private void drawHeatmapLegend(Graphics2D g2, int y) {

		g2.setFont(new Font("SansSerif", Font.BOLD, 11));

		g2.setColor(Color.WHITE);

		g2.drawString("Routing Congestion", MARGIN, y);

		String[] labels = { "Low", "Moderate", "High", "Critical" };

		Color[] legendColors = { new Color(34, 197, 94), new Color(250, 204, 21), new Color(249, 115, 22),
				new Color(239, 68, 68) };

		for (int i = 0; i < labels.length; i++) {

			int x = MARGIN + i * 115;

			g2.setColor(legendColors[i]);

			g2.fillRect(x, y + 10, 14, 14);

			g2.setColor(Color.WHITE);

			g2.setFont(new Font("SansSerif", Font.PLAIN, 11));

			g2.drawString(labels[i], x + 20, y + 21);
		}
	}

	// Open graphical window
	public static void showWindow(int chipWidth, int chipHeight, ArrayList<ChipComponent> components) {

		SwingUtilities.invokeLater(() -> {

			JFrame frame = new JFrame("SiliconRoute V9");

			frame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);

			frame.add(new ChipVisualizer(chipWidth, chipHeight, components));

			frame.pack();

			frame.setLocationRelativeTo(null);

			frame.setVisible(true);
		});
	}
}
