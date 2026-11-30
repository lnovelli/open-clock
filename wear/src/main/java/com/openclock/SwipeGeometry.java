package com.openclock;

/** Distance to either the user's drag limit or the near edge in the drag direction. */
final class SwipeGeometry {
    static float limit(float x, float y, float width, float height, float vx, float vy,
                       boolean round, float dragLimit, float density) {
        float edge = Float.POSITIVE_INFINITY;
        if (width > 0 && height > 0 && round) {
            float rx = width / 2f, ry = height / 2f;
            float px = (x - rx) / rx, py = (y - ry) / ry;
            float ux = vx / rx, uy = vy / ry;
            float a = ux * ux + uy * uy;
            float b = 2 * (px * ux + py * uy);
            float c = px * px + py * py - 1;
            float discriminant = b * b - 4 * a * c;
            if (a > 0 && discriminant >= 0) edge = (float) ((-b + Math.sqrt(discriminant)) / (2 * a));
        } else if (width > 0 && height > 0) {
            if (vx > 0) edge = Math.min(edge, (width - x) / vx);
            else if (vx < 0) edge = Math.min(edge, -x / vx);
            if (vy > 0) edge = Math.min(edge, (height - y) / vy);
            else if (vy < 0) edge = Math.min(edge, -y / vy);
        }
        // Touch coordinates can stop short of the physical edge.
        float nearEdge = Math.max(12 * density, edge - 8 * density);
        return Math.max(1, Math.min(dragLimit, nearEdge));
    }
    private SwipeGeometry() { }
}
