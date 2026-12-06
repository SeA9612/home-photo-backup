package com.homephotobackup.app.data

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat

/** 백업에 필요한 권한 상태. */
data class PermissionState(
    /** 사진과 동영상 "모두 허용". "일부만 허용"은 허용하지 않은 것으로 본다. */
    val photos: Boolean,
    /** "일부만 허용"을 고른 상태(Android 14 이상). 백업할 수 없으므로 "모두 허용"으로 바꾸도록 안내한다. */
    val photosPartial: Boolean,
    /** 사진에 기록된 촬영 위치를 지우지 않고 읽기. */
    val mediaLocation: Boolean,
) {
    val allGranted get() = photos && mediaLocation
}

object Permissions {

    /** 시스템 권한 창으로 요청할 권한. 위치 정보 권한은 사진 권한과 함께 요청해야 창이 한 번만 뜬다. */
    val requestList: Array<String> = buildList {
        add(Manifest.permission.READ_MEDIA_IMAGES)
        add(Manifest.permission.READ_MEDIA_VIDEO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        }
        add(Manifest.permission.ACCESS_MEDIA_LOCATION)
    }.toTypedArray()

    fun check(context: Context): PermissionState {
        fun granted(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
        val photos = granted(Manifest.permission.READ_MEDIA_IMAGES) && granted(Manifest.permission.READ_MEDIA_VIDEO)
        val partial = !photos && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        return PermissionState(
            photos = photos,
            photosPartial = partial,
            mediaLocation = granted(Manifest.permission.ACCESS_MEDIA_LOCATION),
        )
    }

    /** 이 앱의 설정 화면(애플리케이션 정보)을 연다. */
    fun openAppSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}
