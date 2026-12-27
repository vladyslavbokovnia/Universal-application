package im.manus.universalhost

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import kotlin.math.min

/** Значки модулей для экрана модулей и экрана настроек. */
object IconFactory {

    /**
     * Запасной значок без букв: белые квадраты 3×3, симметричный узор из названия (разные названия
     * различимы и на чёрно-белом экране); при framed = true вокруг узора скруглённая рамка.
     */
    @JvmOverloads
    fun monogram(name: String, px: Int, framed: Boolean = true): Bitmap {
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = Color.WHITE
        if (framed) {
            val stroke = px * 0.045f
            p.style = Paint.Style.STROKE
            p.strokeWidth = stroke
            val r = RectF(stroke, stroke, px - stroke, px - stroke)
            c.drawRoundRect(r, px * 0.22f, px * 0.22f, p)
        }
        p.style = Paint.Style.FILL
        // 6 бит узора (левый и средний столбцы, правый повторяет левый); число клеток не меньше двух
        var bits = (name.hashCode() * -1640531535) ushr 26
        if (Integer.bitCount(bits) < 2) bits = bits or 0b010101
        val cell = px * (if (framed) 0.18f else 0.26f)
        val start = (px - 3 * cell) / 2f
        val gap = cell * 0.08f
        for (row in 0 until 3) {
            for (col in 0 until 3) {
                if (bits and (1 shl (row * 2 + min(col, 2 - col))) == 0) continue
                val l = start + col * cell
                val t = start + row * cell
                c.drawRoundRect(RectF(l + gap, t + gap, l + cell - gap, t + cell - gap), gap, gap, p)
            }
        }
        return bmp
    }

    /** Знак «выключено»: диагональная белая черта с чёрной каймой, видна и поверх белого значка. */
    fun drawCross(c: Canvas, area: RectF) {
        val side = min(area.width(), area.height())
        val half = side * 0.40f
        val cx = area.centerX()
        val cy = area.centerY()
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
        p.color = Color.BLACK
        p.strokeWidth = side * 0.16f
        c.drawLine(cx - half, cy + half, cx + half, cy - half, p)
        p.color = Color.WHITE
        p.strokeWidth = side * 0.07f
        c.drawLine(cx - half, cy + half, cx + half, cy - half, p)
    }

    /** Порядок выбора: картинка пользователя, значок из модуля, узор. */
    @JvmOverloads
    fun forModule(ctx: Context, plugin: IPlugin?, name: String, px: Int, framed: Boolean = true): Bitmap {
        val custom = ModuleStorage.imagePath(ctx, name, ModuleStorage.KEY_ICON)
        if (custom != null) ModuleStorage.loadBitmap(custom, px)?.let { return it }
        val own = try {
            (plugin as? ISettingsProvider)?.createIcon(px)
        } catch (t: Throwable) {
            null
        }
        return own ?: monogram(name, px, framed)
    }
}
