package top.niunaijun.blackboxa.view.base

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar


open class BaseActivity : AppCompatActivity() {
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP && ValueAnimator.areAnimatorsEnabled()) {
            pressedButton(window.decorView)?.let { button ->
                val distance = 3f * resources.displayMetrics.density
                ObjectAnimator.ofFloat(button, View.TRANSLATION_X, 0f, -distance, distance, -distance / 2, 0f)
                    .apply { duration = 220; setAutoCancel(true) }.start()
            }
        }
        return super.dispatchTouchEvent(event)
    }

    private fun pressedButton(view: View): View? {
        if (view.visibility != View.VISIBLE) return null
        if ((view is Button || view is ImageButton) && view.isEnabled && view.isPressed) return view
        if (view is ViewGroup) {
            for (index in view.childCount - 1 downTo 0) {
                pressedButton(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }


    protected fun initToolbar(toolbar: Toolbar,title:Int, showBack: Boolean = false, onBack: (() -> Unit)? = null) {
        setSupportActionBar(toolbar)
        toolbar.setTitle(title)
        if (showBack) {
            supportActionBar?.let {
                it.setDisplayHomeAsUpEnabled(true)
                toolbar.setNavigationOnClickListener {
                    if (onBack != null) {
                        onBack()
                    }
                    finish()
                }
            }
        }
    }

    protected fun currentUserID():Int{
        return intent.getIntExtra("userID", 0)
    }
}