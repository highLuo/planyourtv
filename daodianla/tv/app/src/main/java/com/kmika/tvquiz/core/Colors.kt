package com.kmika.tvquiz.core

import android.content.Context
import android.os.Build

/**
 * API 22 兼容取色。
 *
 * [Context.getColor] 是 API 23（Android 6.0）才引入的方法，腾讯 OS 电视
 * （Android 5.1.1 / API 22）上直接调用会抛 NoSuchMethodError，安装后一进界面就崩。
 * 低版本退回 API 1 起就有的 [android.content.res.Resources.getColor]。
 *
 * 本工程的色值都定义在 res/values/colors.xml 的静态 <color> 上，不依赖主题属性，
 * 所以两条分支取到的值完全一致。
 */
@Suppress("DEPRECATION")
fun Context.compatColor(colorRes: Int): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        getColor(colorRes)
    } else {
        resources.getColor(colorRes)
    }
