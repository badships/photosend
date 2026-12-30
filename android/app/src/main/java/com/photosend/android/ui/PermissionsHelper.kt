package com.photosend.android.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Centralizes read-only media, location, notification, and camera permission checks
 * across Android 10-12 and Android 13+.
 */
object PermissionsHelper {

    fun requiredMediaPermissions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> {
        return if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            listOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.ACCESS_MEDIA_LOCATION,
            )
        } else {
            listOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.ACCESS_MEDIA_LOCATION,
            )
        }
    }

    fun requiredRuntimePermissions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> {
        val permissions = requiredMediaPermissions(sdkInt).toMutableList()
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return permissions
    }

    fun missingPermissions(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): List<String> {
        return requiredRuntimePermissions(sdkInt).filterNot { isGranted(context, it) }
    }

    fun missingOnboardingPermissions(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): List<String> {
        val missing = missingPermissions(context, sdkInt).toMutableList()
        if (!hasCameraPermission(context)) {
            missing.add(Manifest.permission.CAMERA)
        }
        return missing
    }

    fun hasAllPermissions(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean {
        return missingPermissions(context, sdkInt).isEmpty()
    }

    fun hasCoreMediaPermissions(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean {
        return requiredMediaPermissions(sdkInt).all { isGranted(context, it) }
    }

    fun hasCameraPermission(context: Context): Boolean {
        return isGranted(context, Manifest.permission.CAMERA)
    }

    fun permissionLabel(permission: String): String {
        return when (permission) {
            Manifest.permission.READ_MEDIA_IMAGES -> "读取照片"
            Manifest.permission.READ_MEDIA_VIDEO -> "读取视频"
            Manifest.permission.READ_EXTERNAL_STORAGE -> "读取相册存储"
            Manifest.permission.ACCESS_MEDIA_LOCATION -> "读取原始位置信息（EXIF/GPS）"
            Manifest.permission.POST_NOTIFICATIONS -> "显示同步进度通知"
            Manifest.permission.CAMERA -> "相机扫码"
            else -> permission
        }
    }

    private fun isGranted(context: Context, permission: String): Boolean {
        return ContextCompat.checkSelfPermission(context, permission) ==
            PackageManager.PERMISSION_GRANTED
    }
}
