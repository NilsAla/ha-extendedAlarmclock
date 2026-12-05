package de.alaze.haextendedalarmclock.util

import android.util.Log

object AlarmLog {
    const val TAG = "HAExtAlarm"

    fun d(msg: String) {
        try {
            Log.d(TAG, msg)
        } catch (_: Throwable) {
            // Allow execution in pure JVM unit tests
        }
    }

    fun i(msg: String) {
        try {
            Log.i(TAG, msg)
        } catch (_: Throwable) {
            // Allow execution in pure JVM unit tests
        }
    }

    fun w(msg: String, tr: Throwable? = null) {
        try {
            if (tr != null) Log.w(TAG, msg, tr) else Log.w(TAG, msg)
        } catch (_: Throwable) {
            // Allow execution in pure JVM unit tests
        }
    }

    fun e(msg: String, tr: Throwable? = null) {
        try {
            if (tr != null) Log.e(TAG, msg, tr) else Log.e(TAG, msg)
        } catch (_: Throwable) {
            // Allow execution in pure JVM unit tests
        }
    }
}
