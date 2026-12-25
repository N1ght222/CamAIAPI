package com.example.camaiapi.ui

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.StateListAnimator
import android.view.View

/** Кнопка «проседает» под пальцем и пружинит обратно. */
fun View.pressable() {
    fun scale(value: Float, time: Long) = ObjectAnimator.ofPropertyValuesHolder(
        this, PropertyValuesHolder.ofFloat(View.SCALE_X, value), PropertyValuesHolder.ofFloat(View.SCALE_Y, value)
    ).setDuration(time)
    stateListAnimator = StateListAnimator().apply {
        addState(intArrayOf(android.R.attr.state_pressed), scale(0.88f, 80))
        addState(intArrayOf(), scale(1f, 180))
    }
}
