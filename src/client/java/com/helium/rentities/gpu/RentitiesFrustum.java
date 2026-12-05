package com.helium.rentities.gpu;

/**
 * Conservative CPU frustum test used when the active graphics API does not
 * expose the compute/SSBO path required by the original Rentities culler.
 *
 * Planes are supplied in world space as six consecutive (x, y, z, distance)
 * groups. Invalid or missing plane data fails open so a bad culling input can
 * never make an entity disappear.
 */
public final class RentitiesFrustum {
    public static final int PLANE_COUNT = 6;
    public static final int COMPONENTS_PER_PLANE = 4;
    public static final int REQUIRED_COMPONENTS = PLANE_COUNT * COMPONENTS_PER_PLANE;

    private RentitiesFrustum() {
    }

    public static boolean sphereVisible(
            float centerX,
            float centerY,
            float centerZ,
            float radius,
            float[] planes
    ) {
        return sphereVisible(centerX, centerY, centerZ, radius, planes, 0);
    }

    public static boolean sphereVisible(
            float centerX,
            float centerY,
            float centerZ,
            float radius,
            float[] planes,
            int planeOffset
    ) {
        if (planes == null || planeOffset < 0 || planes.length - planeOffset < REQUIRED_COMPONENTS
                || !Float.isFinite(centerX) || !Float.isFinite(centerY) || !Float.isFinite(centerZ)
                || !Float.isFinite(radius) || radius < 0.0F) {
            return true;
        }

        for (int plane = 0; plane < PLANE_COUNT; plane++) {
            int offset = planeOffset + plane * COMPONENTS_PER_PLANE;
            float x = planes[offset];
            float y = planes[offset + 1];
            float z = planes[offset + 2];
            float distance = planes[offset + 3];

            if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z) || !Float.isFinite(distance)) {
                return true;
            }

            float signedDistance = x * centerX + y * centerY + z * centerZ + distance;
            float normalLength = (float) Math.sqrt(x * x + y * y + z * z);
            if (!Float.isFinite(signedDistance) || !Float.isFinite(normalLength) || normalLength == 0.0F) {
                return true;
            }

            if (signedDistance < -radius * normalLength) {
                return false;
            }
        }

        return true;
    }
}
