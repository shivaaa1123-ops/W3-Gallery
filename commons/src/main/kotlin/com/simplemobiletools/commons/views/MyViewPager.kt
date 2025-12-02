package com.simplemobiletools.commons.views

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2

class MyViewPager @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    // 🔥 THIS IS THE PROPERTY YOUR ERROR COMPLAINED ABOUT
    val viewPager: ViewPager2 = ViewPager2(context, attrs)

    init {
        addView(viewPager)
    }

    // Mirror old API
    var adapter: RecyclerView.Adapter<*>?
        get() = viewPager.adapter
        set(value) {
            viewPager.adapter = value
        }

    var currentItem: Int
        get() = viewPager.currentItem
        set(value) {
            viewPager.currentItem = value
        }

    fun onPageChangeListener(onPageSelected: (Int) -> Unit) {
        viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                onPageSelected(position)
            }
        })
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        return try {
            super.onInterceptTouchEvent(ev)
        } catch (ignored: Exception) {
            false
        }
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        return try {
            super.onTouchEvent(ev)
        } catch (ignored: Exception) {
            false
        }
    }
}
