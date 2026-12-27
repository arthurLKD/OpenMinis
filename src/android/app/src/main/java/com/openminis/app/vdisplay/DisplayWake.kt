/*
 * Copyright 2026 OpenMinis
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * Portions adapted from Mika (https://github.com/wangzan101/mika, Apache-2.0):
 * per-display wake via IPowerManager.wakeUpWithDisplayId. See NOTICE.
 */
package com.openminis.app.vdisplay

import android.util.Log
import java.lang.reflect.Method

/**
 * Wake one display's power group and leave every other group alone.
 *
 * An OWN_DISPLAY_GROUP virtual display sleeps when the main screen does.
 * InputDispatcher then treats it as non-interactive and drops injected
 * touches. [DisplayAwake]'s per-display userActivity cannot wake a group
 * that is already asleep, and the display-less wake only lights the user's
 * main screen — this object never calls that.
 *
 * AOSP has `wakeUpWithDisplayId(long time, int reason, String details,
 * String opPackageName, int displayId)` on IPowerManager from Android 16.
 * Presence is decided by signature, not by SDK level: a vendor build that
 * backported the method is used; a missing or failing method returns false.
 */
internal object DisplayWake {
    /** PowerManager.WAKE_REASON_APPLICATION (hidden). */
    const val WAKE_REASON_APPLICATION = 2

    /** Attribution string passed as the details argument. */
    const val DETAILS = "openminis:wake"

    private val SIGNATURE = arrayOf<Class<*>>(
        Long::class.javaPrimitiveType!!,
        Int::class.javaPrimitiveType!!,
        String::class.java,
        String::class.java,
        Int::class.javaPrimitiveType!!,
    )

    /** The 5-arg per-display wake, or null when this class does not have that signature. */
    fun method(cls: Class<*>): Method? = cls.methods.firstOrNull {
        it.name == "wakeUpWithDisplayId" && it.parameterTypes.contentEquals(SIGNATURE)
    }

    /**
     * Wake [displayId]'s group through [method].
     * False when [power] or [method] is null, or the call fails.
     * Does not fall back to any other wake.
     */
    fun wake(power: Any?, method: Method?, opPackageName: String, now: Long, displayId: Int): Boolean {
        if (power == null || method == null) return false
        return try {
            method.invoke(power, now, WAKE_REASON_APPLICATION, DETAILS, opPackageName, displayId)
            true
        } catch (t: Throwable) {
            val kind = (t as? java.lang.reflect.InvocationTargetException)?.targetException?.javaClass?.simpleName
                ?: t.javaClass.simpleName
            Log.w(VDisplayShellServer.TAG, "wakeUpWithDisplayId($displayId) failed: $kind")
            false
        }
    }
}
