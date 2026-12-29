package gg.ogzkl.musehand.a11y.shizuku;

import android.os.Bundle;

interface IShizukuScreenService {
    void destroy() = 16777114;
    boolean ping() = 1;
    String dumpTreeJson(int widthPx, int heightPx, float density) = 2;
    byte[] captureJpeg(int maxSide, int targetShortSide, int quality) = 3;
    boolean injectTap(float xPx, float yPx, int durationMs) = 4;
    boolean injectSwipe(float fromXPx, float fromYPx, float toXPx, float toYPx, int durationMs, int dwellMs) = 5;
    boolean setTaskBoost(boolean enabled, IBinder owner) = 7;
    boolean recoverAccessibility(String componentName) = 8;
    String swipeReport(float x, float y, float endX, float endY, int durationMs, int dwellMs) = 10;
    boolean setScaledBoost(boolean enabled, IBinder owner, String scale) = 9;
    byte[] captureJpegFitted(int maxSide, int targetShortSide, int quality, int budgetBytes, boolean reduceResolution) = 11;
    Bundle measuredCapture(int maxSide, int targetShortSide, int quality, int budgetBytes, boolean reduceResolution, boolean gpu) = 12;
}
