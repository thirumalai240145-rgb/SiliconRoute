
package com.siliconroute.routing;

import java.awt.Point;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.PriorityQueue;

import com.siliconroute.model.ChipComponent;
import com.siliconroute.model.Net;

public class AStarRouter {

	// Represents one position in the routing grid
	private static class Node {

		int x;
		int y;
		int g;
		int h;

		Node parent;

		Node(int x, int y, int g, int h, Node parent) {

			this.x = x;
			this.y = y;
			this.g = g;
			this.h = h;
			this.parent = parent;
		}

		int getF() {
			return g + h;
		}
	}

	// Manhattan distance heuristic
	private static int heuristic(int x, int y, int endX, int endY) {

		return Math.abs(endX - x) + Math.abs(endY - y);
	}

	// Find a routing path
	public static ArrayList<Point> route(Net net, int chipWidth, int chipHeight, ArrayList<ChipComponent> components) {

		ChipComponent source = net.getSource();
		ChipComponent destination = net.getDestination();

		int startX = source.getX() + source.getWidth() / 2;

		int startY = source.getY() + source.getHeight() / 2;

		int endX = destination.getX() + destination.getWidth() / 2;

		int endY = destination.getY() + destination.getHeight() / 2;

		// Create routing grid
		boolean[][] blocked = new boolean[chipWidth][chipHeight];

		// Mark unrelated components as obstacles
		for (ChipComponent c : components) {

			if (c == source || c == destination) {
				continue;
			}

			for (int x = c.getX(); x < c.getX() + c.getWidth(); x++) {

				for (int y = c.getY(); y < c.getY() + c.getHeight(); y++) {

					if (x >= 0 && x < chipWidth && y >= 0 && y < chipHeight) {

						blocked[x][y] = true;
					}
				}
			}
		}

		// Check endpoint boundaries
		if (startX < 0 || startX >= chipWidth || startY < 0 || startY >= chipHeight || endX < 0 || endX >= chipWidth
				|| endY < 0 || endY >= chipHeight) {

			return new ArrayList<>();
		}

		if (blocked[startX][startY] || blocked[endX][endY]) {

			return new ArrayList<>();
		}

		// Store minimum known distance
		int[][] bestG = new int[chipWidth][chipHeight];

		for (int[] row : bestG) {
			Arrays.fill(row, Integer.MAX_VALUE);
		}

		// Priority queue for A* search
		PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingInt(Node::getF));

		Node start = new Node(startX, startY, 0, heuristic(startX, startY, endX, endY), null);

		open.add(start);

		bestG[startX][startY] = 0;

		// Four possible movement directions
		int[][] directions = { { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 } };

		while (!open.isEmpty()) {

			Node current = open.poll();

			// Ignore outdated queue entries
			if (current.g > bestG[current.x][current.y]) {
				continue;
			}

			// Destination reached
			if (current.x == endX && current.y == endY) {

				return reconstructPath(current);
			}

			// Explore neighbouring positions
			for (int[] direction : directions) {

				int nextX = current.x + direction[0];
				int nextY = current.y + direction[1];

				// Check chip boundaries
				if (nextX < 0 || nextX >= chipWidth || nextY < 0 || nextY >= chipHeight) {

					continue;
				}

				// Avoid obstacles
				if (blocked[nextX][nextY]) {
					continue;
				}

				int newG = current.g + 1;

				if (newG < bestG[nextX][nextY]) {

					bestG[nextX][nextY] = newG;

					Node next = new Node(nextX, nextY, newG, heuristic(nextX, nextY, endX, endY), current);

					open.add(next);
				}
			}
		}

		// No valid path found
		return new ArrayList<>();
	}

	// Reconstruct the completed path
	private static ArrayList<Point> reconstructPath(Node current) {

		ArrayList<Point> path = new ArrayList<>();

		while (current != null) {

			path.add(new Point(current.x, current.y));

			current = current.parent;
		}

		Collections.reverse(path);

		return path;
	}
}
