/*
 * Copyright (c) 2021 NetFoundry. All rights reserved.
 */

package org.openziti.mobile

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Resources
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import java.time.Duration

fun Int.toDp(): Int = (this / Resources.getSystem().displayMetrics.density).toInt()
fun Int.toPx(): Int = (this * Resources.getSystem().displayMetrics.density).toInt()

fun Duration.format(): String {
    val seconds = this.seconds
    val minutes = this.toMinutes()
    val hours = this.toHours()

    return "%02d:%02d:%02d".format(hours, minutes - hours * 60, seconds - minutes * 60)
}

fun getEnrollmentIntent(application: Application): Intent =
    Intent(application, ZitiEnrollmentActivity::class.java)

/** Android 17 drops connections to the local network until the user grants this permission. */
@ChecksSdkIntAtLeast(api = Build.VERSION_CODES.CINNAMON_BUN)
fun Context.needsLocalNetworkPermission(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
        checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED
