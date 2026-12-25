package com.wangzan101.mika.cap.phone.shell

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.view.Surface
import androidx.annotation.Keep
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.core.device.shell.HelperHandoff
import com.wangzan101.mika.shell.IMikaShell
import kotlin.system.exitProcess

/**
 * Shizuku UserService entry point exposing [ShellService] over Shizuku's bound binder.
 * Instantiated by Shizuku inside the privileged UserService process via reflection.
 */
@Keep
class ShizukuShellUserService : IMikaShell.Stub {
    private val allowedUid: Int
    private val bootstrapOnly: Boolean = Process.myUid() == 0
    private val delegate: ShellService

    @Keep
    constructor(context: Context) : super() {
        ensureMainLooper()
        allowedUid = resolveUid(context)
        delegate = if (bootstrapOnly) {
            ShellService(allowedUid = allowedUid, stateDir = null)
        } else {
            ShellService(allowedUid = allowedUid).apply { recoverMuted() }
        }
    }

    @Keep
    constructor() : super() {
        ensureMainLooper()
        allowedUid = resolveUid(null)
        delegate = if (bootstrapOnly) {
            ShellService(allowedUid = allowedUid, stateDir = null)
        } else {
            ShellService(allowedUid = allowedUid).apply { recoverMuted() }
        }
    }

    private fun requireNonRoot() {
        if (bootstrapOnly) throw SecurityException("Root Shizuku service is restricted to shell-helper bootstrap")
    }

    override fun createDisplay(surface: Surface, width: Int, height: Int, dpi: Int): Int {
        requireNonRoot()
        return delegate.createDisplay(surface, width, height, dpi)
    }

    override fun releaseDisplay(displayId: Int) {
        requireNonRoot()
        delegate.releaseDisplay(displayId)
    }

    override fun startApp(displayId: Int, packageName: String): Int {
        requireNonRoot()
        return delegate.startApp(displayId, packageName)
    }

    override fun topTaskId(displayId: Int): Int {
        requireNonRoot()
        return delegate.topTaskId(displayId)
    }

    override fun moveTask(taskId: Int, displayId: Int): Boolean {
        requireNonRoot()
        return delegate.moveTask(taskId, displayId)
    }

    override fun injectKey(displayId: Int, keyCode: Int): Boolean {
        requireNonRoot()
        return delegate.injectKey(displayId, keyCode)
    }

    override fun injectTap(displayId: Int, x: Int, y: Int): Boolean {
        requireNonRoot()
        return delegate.injectTap(displayId, x, y)
    }

    override fun setAudioMuted(packageName: String, muted: Boolean): Boolean {
        requireNonRoot()
        return delegate.setAudioMuted(packageName, muted)
    }

    override fun restartApp(displayId: Int, packageName: String): Int {
        requireNonRoot()
        return delegate.restartApp(displayId, packageName)
    }

    override fun getAudioMode(packageName: String): String? {
        requireNonRoot()
        return delegate.getAudioMode(packageName)
    }

    override fun setAudioMode(packageName: String, mode: String): Boolean {
        requireNonRoot()
        return delegate.setAudioMode(packageName, mode)
    }

    override fun displayOfTask(taskId: Int): Int {
        requireNonRoot()
        return delegate.displayOfTask(taskId)
    }

    override fun packageOfTask(taskId: Int): String? {
        requireNonRoot()
        return delegate.packageOfTask(taskId)
    }

    override fun readClipText(): String? {
        requireNonRoot()
        return delegate.readClipText()
    }

    override fun recordSystemAudio(seconds: Int, info: android.os.Bundle): android.os.ParcelFileDescriptor? {
        requireNonRoot()
        return delegate.recordSystemAudio(seconds, info)
    }

    override fun findTaskForPackage(packageName: String, userId: Int, displayId: Int): IntArray? {
        requireNonRoot()
        return delegate.findTaskForPackage(packageName, userId, displayId)
    }

    override fun setClipText(text: String): Int {
        requireNonRoot()
        return delegate.setClipText(text)
    }

    override fun restoreClip(): Boolean {
        requireNonRoot()
        return delegate.restoreClip()
    }

    override fun startView(displayId: Int, action: String?, uri: String?, packageName: String?): Int {
        requireNonRoot()
        return delegate.startView(displayId, action, uri, packageName)
    }

    override fun displayOfPackage(packageName: String): Int {
        requireNonRoot()
        return delegate.displayOfPackage(packageName)
    }

    override fun savedClipText(): String? {
        requireNonRoot()
        return delegate.savedClipText()
    }

    override fun restoreClipText(original: String, ours: String): Boolean {
        requireNonRoot()
        return delegate.restoreClipText(original, ours)
    }

    override fun identity(): IntArray = delegate.identity()

    override fun startShellHelper(apkPath: String, packageName: String, appUid: Int, certPin: String, nonce: String): Boolean =
        delegate.startShellHelper(apkPath, packageName, appUid, certPin, nonce)

    override fun releaseAll() = delegate.releaseAll()

    override fun openDevtoolsSocket(name: String): ParcelFileDescriptor? {
        requireNonRoot()
        return delegate.openDevtoolsSocket(name)
    }

    override fun runSystemCommand(displayId: Int, command: String): Bundle {
        requireNonRoot()
        return delegate.runSystemCommand(displayId, command)
    }

    override fun topActivity(displayId: Int): String? {
        requireNonRoot()
        return delegate.topActivity(displayId)
    }

    override fun injectCtrlKey(displayId: Int, keyCode: Int): Int {
        requireNonRoot()
        return delegate.injectCtrlKey(displayId, keyCode)
    }

    override fun listUsers(): String? {
        requireNonRoot()
        return delegate.listUsers()
    }

    override fun listPackages(userId: Int): String? {
        requireNonRoot()
        return delegate.listPackages(userId)
    }

    override fun isSystemPackage(packageName: String): Boolean {
        requireNonRoot()
        return delegate.isSystemPackage(packageName)
    }

    override fun startShare(displayId: Int, packageName: String, text: String): Int {
        requireNonRoot()
        return delegate.startShare(displayId, packageName, text)
    }

    override fun watchMainScreen(windowMs: Int): Int {
        requireNonRoot()
        return delegate.watchMainScreen(windowMs)
    }

    override fun mainArrivals(sinceUptimeMs: Long): Bundle? {
        requireNonRoot()
        return delegate.mainArrivals(sinceUptimeMs)
    }

    override fun userOfTask(taskId: Int): Int {
        requireNonRoot()
        return delegate.userOfTask(taskId)
    }

    override fun injectStroke(displayId: Int, xs: IntArray, ys: IntArray, times: LongArray): Boolean {
        requireNonRoot()
        return delegate.injectStroke(displayId, xs, ys, times)
    }

    override fun startSystemAction(displayId: Int, intent: Intent, asMika: PendingIntent?): Int {
        requireNonRoot()
        return delegate.startSystemAction(displayId, intent, asMika)
    }

    override fun runCommand(command: String): Bundle {
        requireNonRoot()
        return delegate.runCommand(command)
    }

    override fun setRestoreWish(flags: Int) {
        requireNonRoot()
        delegate.setRestoreWish(flags)
    }

    override fun appCopyUsers(): Bundle? {
        requireNonRoot()
        return delegate.appCopyUsers()
    }

    override fun startAppInUser(displayId: Int, packageName: String, userId: Int, cold: Boolean): Int {
        requireNonRoot()
        return delegate.startAppInUser(displayId, packageName, userId, cold)
    }

    override fun displayOfPackageInUser(packageName: String, userId: Int): Int {
        requireNonRoot()
        return delegate.displayOfPackageInUser(packageName, userId)
    }

    override fun wakeDevice(): Boolean {
        requireNonRoot()
        return delegate.wakeDevice()
    }

    override fun dismissDeviceKeyguard(): Boolean {
        requireNonRoot()
        return delegate.dismissDeviceKeyguard()
    }

    override fun enterDeviceCredential(kind: Int, credential: ByteArray, clear: Int): Boolean {
        requireNonRoot()
        return delegate.enterDeviceCredential(kind, credential, clear)
    }

    override fun getAudioModeInUser(packageName: String, userId: Int): String? {
        requireNonRoot()
        return delegate.getAudioModeInUser(packageName, userId)
    }

    override fun setAudioMutedInUser(packageName: String, userId: Int, muted: Boolean): Boolean {
        requireNonRoot()
        return delegate.setAudioMutedInUser(packageName, userId, muted)
    }

    override fun setAudioModeInUser(packageName: String, userId: Int, mode: String): Boolean {
        requireNonRoot()
        return delegate.setAudioModeInUser(packageName, userId, mode)
    }

    override fun visibleOnMainScreen(packageName: String, userId: Int): Boolean {
        requireNonRoot()
        return delegate.visibleOnMainScreen(packageName, userId)
    }

    override fun audibleApps(displayId: Int, keys: Array<String>?): Array<String>? {
        requireNonRoot()
        return delegate.audibleApps(displayId, keys)
    }

    override fun silencePlayers(packageName: String, userId: Int): Boolean {
        requireNonRoot()
        return delegate.silencePlayers(packageName, userId)
    }

    override fun finishDisplay(displayId: Int, keep: Array<String>?, close: Array<String>?): Bundle? {
        requireNonRoot()
        return delegate.finishDisplay(displayId, keep, close)
    }

    override fun revealDeviceCredential(): Boolean {
        requireNonRoot()
        return delegate.revealDeviceCredential()
    }

    override fun injectAsciiText(displayId: Int, taskId: Int, packageName: String, text: String): Int {
        requireNonRoot()
        return delegate.injectAsciiText(displayId, taskId, packageName, text)
    }

    override fun revealDeviceCredentialTap(x: Int, y: Int): Boolean {
        requireNonRoot()
        return delegate.revealDeviceCredentialTap(x, y)
    }

    override fun probeCallAudio(mode: Int): Bundle {
        requireNonRoot()
        return delegate.probeCallAudio(mode)
    }

    override fun openCallAudio(mode: Int, owner: IBinder): Bundle {
        requireNonRoot()
        return delegate.openCallAudio(mode, owner)
    }

    override fun stopCallAudio(owner: IBinder) {
        requireNonRoot()
        delegate.stopCallAudio(owner)
    }

    override fun flushCallAudio(owner: IBinder): Boolean {
        requireNonRoot()
        return delegate.flushCallAudio(owner)
    }

    override fun callAudioStats(owner: IBinder): Bundle {
        requireNonRoot()
        return delegate.callAudioStats(owner)
    }

    override fun listFiles(afterName: String?, limit: Int): Bundle {
        requireNonRoot()
        return delegate.listFiles(afterName, limit)
    }

    override fun openFile(name: String?): Bundle {
        requireNonRoot()
        return delegate.openFile(name)
    }

    override fun searchFiles(name: String?, extension: String?, modifiedAfter: Long, modifiedBefore: Long,
        maxResults: Int, maxEntries: Int, timeoutMs: Int,
    ): Bundle {
        requireNonRoot()
        return delegate.searchFiles(name, extension, modifiedAfter, modifiedBefore, maxResults, maxEntries, timeoutMs)
    }

    override fun setDeviceFilePolicy(protocol: Int, session: String?, revision: Long, enabled: Boolean): Bundle {
        requireNonRoot()
        return delegate.setDeviceFilePolicy(protocol, session, revision, enabled)
    }

    override fun startShareFile(displayId: Int, packageName: String, uri: String, mime: String, text: String): Int {
        requireNonRoot()
        return delegate.startShareFile(displayId, packageName, uri, mime, text)
    }

    override fun resizeDisplay(displayId: Int, surface: Surface, width: Int, height: Int, dpi: Int): Boolean {
        requireNonRoot()
        return delegate.resizeDisplay(displayId, surface, width, height, dpi)
    }

    override fun injectTouchEvent(
        displayId: Int,
        action: Int,
        downTime: Long,
        eventTime: Long,
        pointerIds: IntArray?,
        xs: FloatArray?,
        ys: FloatArray?,
    ): Boolean {
        requireNonRoot()
        return delegate.injectTouchEvent(displayId, action, downTime, eventTime, pointerIds, xs, ys)
    }

    override fun keyInjectState(): Int {
        requireNonRoot()
        return delegate.keyInjectState()
    }

    override fun destroy() {
        runCatching { delegate.releaseAll() }
        exitProcess(0)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        val caller = Binder.getCallingUid()
        if (code == DESTROY_AIDL_TRANSACTION || code == DESTROY_RAW_TRANSACTION) {
            if (caller != allowedUid && caller != Process.myUid() && caller != HelperHandoff.SHELL_UID && caller != 0) {
                throw SecurityException("caller $caller is not allowed")
            }
            runCatching { delegate.releaseAll() }
            reply?.writeNoException()
            exitProcess(0)
        }
        if (code in FIRST_CALL_TRANSACTION..LAST_CALL_TRANSACTION && caller != allowedUid && caller != Process.myUid()) {
            throw SecurityException("caller $caller is not allowed")
        }
        return if (bootstrapOnly) {
            super.onTransact(code, data, reply, flags)
        } else {
            delegate.onTransact(code, data, reply, flags)
        }
    }

    private companion object {
        const val DESTROY_RAW_TRANSACTION = 16777114
        const val DESTROY_AIDL_TRANSACTION = FIRST_CALL_TRANSACTION + DESTROY_RAW_TRANSACTION

        fun ensureMainLooper() {
            if (Looper.getMainLooper() == null) {
                @Suppress("DEPRECATION")
                Looper.prepareMainLooper()
            }
        }

        fun resolveUid(context: Context?): Int {
            val fromContext = runCatching {
                context?.takeIf { it.packageName == BuildConfig.APPLICATION_ID }?.applicationInfo?.uid
            }.getOrNull()
            if (fromContext != null && fromContext > 0 && fromContext != HelperHandoff.SHELL_UID && fromContext != Process.SYSTEM_UID) {
                return fromContext
            }
            val pm = runCatching { context?.packageManager }.getOrNull() ?: ShellContext.create().packageManager
            return pm.getApplicationInfo(BuildConfig.APPLICATION_ID, 0).uid
        }
    }
}
