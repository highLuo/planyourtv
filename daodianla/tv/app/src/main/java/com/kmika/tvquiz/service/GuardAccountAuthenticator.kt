package com.kmika.tvquiz.service

import android.accounts.AbstractAccountAuthenticator
import android.accounts.Account
import android.accounts.AccountAuthenticatorResponse
import android.accounts.NetworkErrorException
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.IBinder

/**
 * 账户认证器（改造项 ① 的配套组件）。
 *
 * SyncAdapter 必须挂在一个「账户类型」下，而账户类型要由系统认得，
 * 就得声明一个 AccountAuthenticator。本项目**不需要真正的登录**：
 * 这个账户纯粹是同步框架的锚点，用来让 system_server 周期性 bind 我们的 SyncAdapter。
 *
 * 所以这里所有需要交互的方法都返回 null（表示「不支持该操作」），
 * 全流程不弹任何登录界面、不联网、不存取凭据。
 */
class GuardAccountAuthenticator(context: Context) : AbstractAccountAuthenticator(context) {

    /** 不支持在系统「添加账户」里手动添加，账户由应用自己静默登记 */
    override fun addAccount(
        response: AccountAuthenticatorResponse?,
        accountType: String?,
        authTokenType: String?,
        requiredFeatures: Array<out String>?,
        options: Bundle?
    ): Bundle? = null

    override fun confirmCredentials(
        response: AccountAuthenticatorResponse?,
        account: Account?,
        options: Bundle?
    ): Bundle? = null

    override fun getAuthToken(
        response: AccountAuthenticatorResponse?,
        account: Account?,
        authTokenType: String?,
        options: Bundle?
    ): Bundle? = null

    override fun getAuthTokenLabel(authTokenType: String?): String? = null

    override fun updateCredentials(
        response: AccountAuthenticatorResponse?,
        account: Account?,
        authTokenType: String?,
        options: Bundle?
    ): Bundle? = null

    override fun editProperties(
        response: AccountAuthenticatorResponse?,
        accountType: String?
    ): Bundle? = null

    @Throws(NetworkErrorException::class)
    override fun hasFeatures(
        response: AccountAuthenticatorResponse?,
        account: Account?,
        features: Array<out String>?
    ): Bundle? = null
}

/** 认证器的 Service 载体（Manifest 里以 android.accounts.AccountAuthenticator 声明） */
class GuardAuthenticatorService : Service() {

    private var authenticator: GuardAccountAuthenticator? = null

    override fun onCreate() {
        super.onCreate()
        authenticator = GuardAccountAuthenticator(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder? = authenticator?.iBinder

    override fun onDestroy() {
        authenticator = null
        super.onDestroy()
    }
}
