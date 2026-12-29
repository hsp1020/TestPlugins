package com.hsp1020.elevate

import android.content.Context
import android.graphics.*
import android.graphics.drawable.Drawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ImageSpan
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.lagradost.cloudstream3.R

/** Two independent flags; reuse the native hearing icon and a matching outlined vector robot. */
internal object OnlineSubtitleIcons {
    private class Flags(val ear: Drawable?,val ai: Boolean,val color: Int,val unit: Int): Drawable() {
        private val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color=this@Flags.color; style=Paint.Style.STROKE; strokeWidth=1.8f
            strokeJoin=Paint.Join.ROUND;strokeCap=Paint.Cap.ROUND
        }
        override fun getIntrinsicWidth()=unit*(if(ear!=null&&ai) 2 else 1)
        override fun getIntrinsicHeight()=unit
        override fun draw(canvas: Canvas) {
            val size=bounds.height().coerceAtMost(unit)
            var x=bounds.left
            if(ear!=null) {
                ear.setBounds(x,bounds.top,x+size,bounds.top+size);ear.draw(canvas);x+=size
            }
            if(ai) {
                canvas.save();canvas.translate(x.toFloat(),bounds.top.toFloat())
                canvas.scale(size/24f,size/24f)
                canvas.drawRoundRect(4f,7f,20f,20f,3f,3f,paint)
                canvas.drawLine(12f,7f,12f,3.5f,paint);canvas.drawCircle(12f,2.5f,1f,paint)
                canvas.drawLine(2f,11f,2f,16f,paint);canvas.drawLine(22f,11f,22f,16f,paint)
                canvas.drawCircle(8.5f,12f,0.8f,paint);canvas.drawCircle(15.5f,12f,0.8f,paint)
                canvas.drawLine(9f,16.5f,15f,16.5f,paint)
                canvas.restore()
            }
        }
        override fun setAlpha(alpha:Int){paint.alpha=alpha;ear?.alpha=alpha}
        override fun setColorFilter(filter:ColorFilter?){paint.colorFilter=filter;ear?.colorFilter=filter}
        @Deprecated("Deprecated in Android") override fun getOpacity()=PixelFormat.TRANSLUCENT
    }
    // Center the inline flag on the font's own line metrics, including descenders.
    // Unlike ALIGN_CENTER (API 29+), this also works on older Android versions.
    private class CenteredFlagsSpan(private val flags: Drawable) : ImageSpan(flags) {
        private fun iconTop(paint: Paint): Float =
            (paint.ascent() + paint.descent() - flags.bounds.height()) / 2f

        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int,
                             fm: Paint.FontMetricsInt?): Int {
            if (fm != null) {
                paint.getFontMetricsInt(fm)
                val top = iconTop(paint)
                val iconAscent = kotlin.math.floor(top).toInt()
                val iconDescent = kotlin.math.ceil(top + flags.bounds.height()).toInt()
                fm.ascent = minOf(fm.ascent, iconAscent)
                fm.descent = maxOf(fm.descent, iconDescent)
                fm.top = minOf(fm.top, fm.ascent)
                fm.bottom = maxOf(fm.bottom, fm.descent)
            }
            return flags.bounds.width()
        }

        override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int,
                          x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
            canvas.save()
            canvas.translate(x - flags.bounds.left, y + iconTop(paint) - flags.bounds.top)
            flags.draw(canvas)
            canvas.restore()
        }
    }

    private fun icon(ctx:Context,sdh:Boolean,ai:Boolean,color:Int, size:Int?=null):Drawable? {
        if(!sdh&&!ai)return null
        val ear=if(sdh)ContextCompat.getDrawable(ctx,R.drawable.ic_baseline_hearing_24)?.mutate()?.apply{setTint(color)}else null
        val unit=size ?: (24*ctx.resources.displayMetrics.density+.5f).toInt()
        return Flags(ear,ai,color,unit).apply { setBounds(0,0,intrinsicWidth,intrinsicHeight) }
    }
    fun bind(view:ImageView,sdh:Boolean,ai:Boolean,color:Int) {
        val flags=icon(view.context,sdh,ai,color)
        view.setImageDrawable(flags)
        view.layoutParams=view.layoutParams.apply {
            width=flags?.intrinsicWidth ?: (24*view.resources.displayMetrics.density+.5f).toInt()
        }
        view.contentDescription=listOfNotNull("SDH".takeIf{sdh},"AI translated".takeIf{ai}).joinToString(", ")
    }
    fun bind(view:TextView,item:OnlineSubtitleResolver.Candidate?) {
        val prior=view.compoundDrawablesRelative
        if (prior[2] is Flags) view.setCompoundDrawablesRelative(prior[0],prior[1],null,prior[3])
        val flags=icon(view.context,item?.sdh==true,item?.ai==true,view.currentTextColor,
            (view.textSize*1.15f).toInt().coerceAtLeast(1)) ?: return
        val label=SpannableStringBuilder(view.text)
        label.append(" \uFFFC")
        label.setSpan(CenteredFlagsSpan(flags),label.length-1,label.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        view.text=label
    }
}
