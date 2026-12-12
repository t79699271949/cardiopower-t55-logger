package ru.cardiopower.logger;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

import java.util.Locale;

/** Простой график по времени: рисуется на Canvas, без сторонних библиотек. */
public class ChartView extends View {

    private float[] vals = new float[0];
    private String caption = "";
    private String unit = "км/ч";
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);

    public ChartView(Context c) {
        super(c);
        line.setColor(0xFF35D07F);
        line.setStrokeWidth(5f);
        line.setStyle(Paint.Style.STROKE);
        fill.setColor(0x3335D07F);
        fill.setStyle(Paint.Style.FILL);
        grid.setColor(0xFF2A3340);
        grid.setStrokeWidth(2f);
        text.setColor(0xFF9FB3C8);
        text.setTextSize(26f);
    }

    public void setData(float[] v, String cap, String u) {
        vals = (v == null) ? new float[0] : v;
        caption = cap == null ? "" : cap;
        unit = u == null ? "км/ч" : u;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth();
        int h = getHeight();
        int padL = 20, padR = 20, padT = 46, padB = 46;
        c.drawColor(0xFF151B22);

        float max = 0.1f;
        for (float v : vals) if (v > max) max = v;
        max = max * 1.15f;

        for (int i = 0; i <= 4; i++) {
            float y = padT + (h - padT - padB) * i / 4f;
            c.drawLine(padL, y, w - padR, y, grid);
        }

        c.drawText(String.format(Locale.US, "макс %.1f %s", max / 1.15f, unit), padL + 4, padT - 16, text);
        if (caption.length() > 0) c.drawText(caption, padL + 4, h - 14, text);

        if (vals.length > 1) {
            Path p = new Path();
            Path a = new Path();
            float areaBottom = h - padB;
            for (int i = 0; i < vals.length; i++) {
                float x = padL + (w - padL - padR) * i / (float) (vals.length - 1);
                float y = areaBottom - (h - padT - padB) * vals[i] / max;
                if (i == 0) {
                    p.moveTo(x, y);
                    a.moveTo(x, areaBottom);
                    a.lineTo(x, y);
                } else {
                    p.lineTo(x, y);
                    a.lineTo(x, y);
                }
            }
            a.lineTo(w - padR, areaBottom);
            a.close();
            c.drawPath(a, fill);
            c.drawPath(p, line);
        } else {
            c.drawText("нет данных", padL + 4, (padT + h - padB) / 2f, text);
        }
    }
}
