package df.root;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

/**
 * Bottom fade over the log panel. Draws a LinearGradient with explicit positions
 * so the curve can be aggressive (steep late falloff) while still starting
 * at fully transparent - no visible seam at the top edge. The opaque end is the
 * panel's own #1C1C1E fill, not black, so the last lines dissolve into the card
 * the log now sits in.
 */
public class BottomFadeView extends View {

    private final Paint paint = new Paint();

    // Fade curve: nothing at all for the first half, then a long easy slope -
    // 25% at half way, 60% at three quarters, solid only in the last tenth. The
    // old curve was already 40% grey at a third of the way down and solid at 82%,
    // which swallowed half the readable log and left the bottom of the box as
    // dead space. The stops carry the panel's fill (#1C1C1E) with the alpha
    // ramping up, so "solid" means solid panel, never a black band inside it.
    private static final int[] COLORS = {
            0x001C1C1E,
            0x401C1C1E,
            0x991C1C1E,
            0xFF1C1C1E,
            0xFF1C1C1E
    };
    private static final float[] POSITIONS = {0f, 0.50f, 0.72f, 0.93f, 1f};

    public BottomFadeView(Context context) {
        super(context);
    }

    public BottomFadeView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public BottomFadeView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        paint.setShader(new LinearGradient(0, 0, 0, h, COLORS, POSITIONS, Shader.TileMode.CLAMP));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawRect(0, 0, getWidth(), getHeight(), paint);
    }
}
