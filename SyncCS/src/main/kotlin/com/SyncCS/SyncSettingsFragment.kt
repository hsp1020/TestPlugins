package com.SyncCS

import android.app.Dialog
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.Typeface
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Toast
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class SyncSettingsFragment : DialogFragment() {
    private var statusLabel: TextView? = null
    private var accountDialog: AlertDialog? = null
    private var githubLoginJob: Job? = null
    private data class SyncProgress(val dialog: AlertDialog, val bar: ProgressBar, val label: TextView)

    private fun showSyncProgress(message: String = "Synchronizing..."): SyncProgress {
        val context = requireContext()
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 22), dp(context, 18), dp(context, 22), dp(context, 18))
        }
        val spinner = ProgressBar(context).apply { isIndeterminate = true }
        body.addView(spinner, LinearLayout.LayoutParams(dp(context, 36), dp(context, 36)))
        val text = TextView(context).apply {
            text = message
            textSize = 16f
            setPadding(dp(context, 18), 0, 0, 0)
        }
        body.addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val dialog = AlertDialog.Builder(context)
            .setTitle("SyncCS")
            .setView(body)
            .setCancelable(false)
            .create()
        dialog.show()
        return SyncProgress(dialog, spinner, text)
    }

    private suspend fun finishSyncProgress(
        progress: SyncProgress, result: String, restartAfter: Boolean = false
    ): Boolean {
        val success = result.startsWith("Synced:")
        statusLabel?.text = result
        if (success) {
            progress.bar.visibility = View.GONE
            progress.label.text = if (result.startsWith("Synced: downloaded 0, uploaded 0")) {
                "Sync complete · Already up to date"
            } else {
                "Sync complete"
            }
            delay(1500L)
            if (restartAfter) {
                progress.label.text = "Restarting CloudStream..."
                // Keep the dialog visible long enough for this transition to render.
                delay(850L)
            } else {
                progress.dialog.dismiss()
            }
        } else {
            progress.dialog.dismiss()
            if (isAdded) {
                AlertDialog.Builder(requireContext())
                    .setTitle("Sync failed")
                    .setMessage(result)
                    .setPositiveButton("Close", null)
                    .show()
            }
        }
        return success
    }


    // Device Flow has no OAuth redirect. Bring our existing task forward once
    // GitHub confirms the code. This removes an authorization tab when the
    // browser shares our task; Android may block cross-task foreground jumps.
    private fun returnToCloudStreamAfterAuthorization(host: Activity) {
        if (host.isFinishing || host.isDestroyed) return
        try {
            host.startActivity(Intent(host, host.javaClass).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
        } catch (_: Exception) {
            // An external browser owns its own task; it cannot be closed by an
            // extension. The user can return with Android Back or Recents.
        }
    }

    private fun restartCloudStreamAfterFirstSignIn(context: Context): Boolean {
        val app = context.applicationContext
        val launchComponent = app.packageManager
            .getLaunchIntentForPackage(app.packageName)?.component ?: return false
        return try {
            // Match StremioC's settings-import restart. Only reached after the
            // first successful GitHub sign-in AND completed sync.
            app.startActivity(Intent.makeRestartActivityTask(launchComponent))
            Runtime.getRuntime().exit(0)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun displayBackupTime(timestamp: String): String {
        val pattern = if (timestamp.endsWith(" UTC"))
            "yyyy-MM-dd HH:mm:ss 'UTC'" else "yyyy-MM-dd'T'HH:mm:ss'Z'"
        val date = runCatching {
            java.text.SimpleDateFormat(pattern, java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
                isLenient = false
            }.parse(timestamp)
        }.getOrNull() ?: return timestamp
        return java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss z",
            java.util.Locale.getDefault()).apply {
            timeZone = java.util.TimeZone.getDefault()
        }.format(date)
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun column(context: Context): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(context, 20), dp(context, 8), dp(context, 20), dp(context, 12))
    }

    private fun secondary(context: Context, value: String): TextView =
        TextView(context).apply {
            text = value
            textSize = 13f
            alpha = 0.78f
        }

    // The custom column starts at 20dp while the native alert title starts at
    // 24dp. Match only the introductory/status text to the title's start edge.
    private fun dialogIntro(context: Context, value: String, top: Int = 0, bottom: Int = 0): TextView =
        secondary(context, value).apply {
            val inset = dp(context, 24) - dp(context, 20)
            setPaddingRelative(inset, dp(context, top), inset, dp(context, bottom))
        }

    private fun scroll(context: Context, body: View): ScrollView =
        ScrollView(context).apply {
            isFillViewport = false
            addView(body)
        }

    private fun settingRow(
        context: Context,
        title: String,
        description: String,
        action: (LinearLayout) -> Unit
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(context, 12), dp(context, 12), dp(context, 12), dp(context, 12))
        minimumHeight = dp(context, 60)
        val ripple = TypedValue()
        if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
            && ripple.resourceId != 0) {
            setBackgroundResource(ripple.resourceId)
        }
        addView(TextView(context).apply {
            text = title
            textSize = 16f
        })
        addView(secondary(context, description))
        isClickable = true
        isFocusable = true
        contentDescription = "$title. $description"
        setOnClickListener { action(this) }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val context = requireContext()
        val config = SyncConfiguration(context)
        val body = column(context)

        val status = dialogIntro(context, statusText(config), top = 4, bottom = 12)
        statusLabel = status
        body.addView(status)

        body.addView(settingRow(
            context,
            "GitHub Login",
            "Direct encrypted backup in your private GitHub repository"
        ) {
            showAccountDialog()
        })

        body.addView(settingRow(
            context,
            "Sync Now",
            "Synchronize library, accounts and extensions"
        ) { row ->
            val host = requireActivity()
            row.isEnabled = false
            lifecycleScope.launch {
                val progress = showSyncProgress()
                try {
                    val outcome = withContext(Dispatchers.IO) {
                        SyncCoordinator.synchronize(host.applicationContext, host)
                    }
                    if (finishSyncProgress(progress, outcome) && isAdded) {
                        dismissAllowingStateLoss()
                    }
                } catch (cancelled: CancellationException) {
                    progress.dialog.dismiss()
                    throw cancelled
                } catch (error: Exception) {
                    finishSyncProgress(
                        progress, "Sync failed: " + (error.message ?: error.javaClass.simpleName).take(160)
                    )
                } finally {
                    row.isEnabled = true
                }
            }
        })

        body.addView(settingRow(
            context,
            "Restore Backup",
            "Device originals and GitHub backup history"
        ) {
            showBackupHistory()
        })

        body.addView(settingRow(
            context,
            "Manage Devices",
            "Connected devices, last data upload and remote disconnection"
        ) {
            showDeviceManagement()
        })

        body.addView(secondary(
            context,
            "Shared: library, accounts, extensions, source priorities.\n" +
                "Device-only: appearance, decoder, subtitle display."
        ).apply {
            setPadding(dp(context, 12), dp(context, 14), dp(context, 12), dp(context, 2))
        })

        return AlertDialog.Builder(context)
            .setTitle("SyncCS")
            .setView(scroll(context, body))
            .setPositiveButton("Close", null)
            .create()
    }

    private fun statusText(config: SyncConfiguration): String {
        val status = if (config.isDeviceRevoked()) {
            SyncDeviceRevoked().message.orEmpty()
        } else if (SyncAuthGuard.needsReauthentication(config)) {
            if (SyncAuthGuard.mayRecover(config))
                "GitHub authorization rejected (HTTP 401); automatic recovery pending."
            else "GitHub authorization rejected (HTTP 401); open GitHub Login to reauthorize."
        } else if (config.preferences.getBoolean("github_recovery_in_progress", false)) {
            "Backup revision recovery in progress"
        } else if (config.active()) {
            val runtime = SyncCoordinator.lastStatus
            if (runtime == "Not connected") {
                if (SyncBaselineStore.isCurrent(requireContext(), config))
                    "Connected · GitHub backup linked"
                else "Connected · Initial synchronization pending"
            } else runtime
        } else "Not connected"
        return "$status  ·  ${config.deviceName}"
    }

    override fun onResume() {
        super.onResume()
        statusLabel?.text = statusText(SyncConfiguration(requireContext()))
    }

    private class EyeIcon(private val iconColor: Int, private val visible: Boolean, private val iconSize: Int) : Drawable() {
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.8f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = iconColor
        }

        override fun draw(canvas: Canvas) {
            if (bounds.isEmpty) return
            val scale = minOf(bounds.width(), bounds.height()) / 24f
            val saved = canvas.save()
            canvas.translate(bounds.exactCenterX() - 12f * scale, bounds.exactCenterY() - 12f * scale)
            canvas.scale(scale, scale)
            val outline = Path().apply {
                moveTo(2f, 12f)
                cubicTo(5f, 8f, 8f, 6f, 12f, 6f)
                cubicTo(16f, 6f, 19f, 8f, 22f, 12f)
                cubicTo(19f, 16f, 16f, 18f, 12f, 18f)
                cubicTo(8f, 18f, 5f, 16f, 2f, 12f)
                close()
            }
            canvas.drawPath(outline, pen)
            canvas.drawCircle(12f, 12f, 3f, pen)
            if (!visible) canvas.drawLine(3f, 21f, 21f, 3f, pen)
            canvas.restoreToCount(saved)
        }

        override fun setAlpha(alpha: Int) {
            pen.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            pen.colorFilter = colorFilter
            invalidateSelf()
        }

        @Suppress("DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        override fun getIntrinsicWidth(): Int = iconSize
        override fun getIntrinsicHeight(): Int = iconSize
    }

    private fun labeledField(
        context: Context,
        body: LinearLayout,
        title: String,
        hint: String,
        value: String = "",
        kind: Int = InputType.TYPE_CLASS_TEXT,
        done: Boolean = false,
        revealToggle: Boolean = false
    ): EditText {
        body.addView(TextView(context).apply {
            text = title
            textSize = 14f
            setPadding(0, dp(context, 12), 0, dp(context, 2))
        })
        val field = EditText(context).apply {
            inputType = kind
            setSingleLine(true)
            if ((kind and InputType.TYPE_MASK_VARIATION) == InputType.TYPE_TEXT_VARIATION_PASSWORD) {
                transformationMethod = PasswordTransformationMethod.getInstance()
            }
            textSize = 16f
            this.hint = hint
            setText(value)
            imeOptions = if (done) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NEXT
        }
        if (revealToggle) {
            val line = FrameLayout(context)
            val textParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            line.addView(field, textParams)

            // Reserve space within the native text field; keep its underline across the row.
            field.setPadding(
                field.paddingLeft, field.paddingTop,
                field.paddingRight + dp(context, 48), field.paddingBottom
            )
            var revealed = false
            val toggle = ImageButton(context).apply {
                val ripple = TypedValue()
                if (context.theme.resolveAttribute(
                        android.R.attr.selectableItemBackgroundBorderless, ripple, true
                    ) && ripple.resourceId != 0
                ) {
                    setBackgroundResource(ripple.resourceId)
                } else {
                    background = null
                }
                scaleType = android.widget.ImageView.ScaleType.CENTER
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                contentDescription = "Show recovery passphrase"
                setImageDrawable(EyeIcon(field.currentTextColor, false, dp(context, 24)))
                setOnClickListener {
                    val selectionStart = field.selectionStart.coerceAtLeast(0)
                    val selectionEnd = field.selectionEnd.coerceAtLeast(0)
                    revealed = !revealed
                    field.transformationMethod =
                        if (revealed) null else PasswordTransformationMethod.getInstance()
                    val length = field.text?.length ?: 0
                    field.setSelection(
                        selectionStart.coerceAtMost(length),
                        selectionEnd.coerceAtMost(length)
                    )
                    setImageDrawable(EyeIcon(field.currentTextColor, revealed, dp(context, 24)))
                    contentDescription =
                        if (revealed) "Hide recovery passphrase" else "Show recovery passphrase"
                }
            }
            line.addView(toggle, FrameLayout.LayoutParams(
                dp(context, 48), dp(context, 48),
                Gravity.END or Gravity.CENTER_VERTICAL
            ))
            body.addView(line, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        } else {
            body.addView(field, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        return field
    }

    private class DeviceControlLayoutException(cause: Throwable) : IllegalStateException(cause)

    private fun deviceRow(
        context: Context, title: String, subtitle: String,
        action: (() -> Unit)?
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(context, 12), dp(context, 12), dp(context, 12), dp(context, 12))
        minimumHeight = dp(context, 60)
        val labels = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                text = title
                textSize = 16f
            })
            addView(secondary(context, subtitle))
        }
        addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (action != null) {
            try {
                // Inflate the actual main SyncCS dialog's positive Close button XML
                // with its already-installed AppCompat/Material inflater factory.
                // This retains the host's WhiteButton.Dialog style, not the nested
                // Manage Devices dialog's negative Close style.
                val settingsDialog = requireDialog() as AlertDialog
                val liveClose = checkNotNull(settingsDialog.getButton(AlertDialog.BUTTON_POSITIVE))
                val themed = settingsDialog.context
                val attrs = themed.obtainStyledAttributes(null, intArrayOf(android.R.attr.layout),
                    androidx.appcompat.R.attr.alertDialogStyle, 0)
                val layout = try { attrs.getResourceId(0, 0) } finally { attrs.recycle() }
                require(layout != 0) { "Native alert dialog layout is unavailable" }
                val contentParent = settingsDialog.findViewById<ViewGroup>(android.R.id.content)
                val template = LayoutInflater.from(themed).inflate(layout, contentParent, false)
                val disconnectButton = checkNotNull(template.findViewById<TextView>(android.R.id.button1))
                check(disconnectButton.javaClass == liveClose.javaClass) {
                    "Native dialog button inflater class mismatch"
                }
                val params = (disconnectButton.layoutParams as? LinearLayout.LayoutParams)
                    ?.let { LinearLayout.LayoutParams(it) }
                    ?: LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT)
                (disconnectButton.parent as ViewGroup).removeView(disconnectButton)
                disconnectButton.apply {
                    id = View.generateViewId()
                    text = "Disconnect"
                    contentDescription = "Disconnect $title"
                    visibility = View.VISIBLE
                    isFocusable = true
                    setOnClickListener { action() }
                }
                addView(disconnectButton, params)
            } catch (error: Exception) {
                throw DeviceControlLayoutException(error)
            } catch (error: LinkageError) {
                throw DeviceControlLayoutException(error)
            }
        }
    }

    private fun showDeviceControlsUnavailable(host: Activity) {
        AlertDialog.Builder(host).setTitle("Device controls unavailable")
            .setMessage("CloudStream's native dialog button layout could not be loaded. " +
                "No device was disconnected.")
            .setPositiveButton("Close", null).show()
    }

    private fun confirmLocalDeviceDisconnect(
        host: Activity, config: SyncConfiguration, picker: AlertDialog,
        expectedAccount: String?, expectedDevice: String?
    ) {
        AlertDialog.Builder(host)
            .setTitle("Disconnect SyncCS")
            .setMessage("Disconnect this device locally? Cloud backups, the GitHub device registry " +
                "and data on other devices will be preserved.")
            .setPositiveButton("Disconnect") { _, _ ->
                if (config.preferences.getString("github_account_id", null) != expectedAccount ||
                    config.preferences.getString("device_id", null) != expectedDevice) {
                    picker.dismiss()
                    AlertDialog.Builder(host).setTitle("Sync account changed")
                        .setMessage("Reload the device list before disconnecting.")
                        .setPositiveButton("Close", null).show()
                } else if (LocalSyncJournal.pending(host)) {
                    AlertDialog.Builder(host)
                        .setTitle("Local rollback must finish")
                        .setMessage("A previous restore did not complete. Open CloudStream " +
                            "in the foreground and complete recovery before disconnecting.")
                        .setPositiveButton("Close", null).show()
                } else {
                    config.clearAccount()
                    picker.dismiss()
                    statusLabel?.text = statusText(config)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // Keep local sign-out available even when GitHub cannot return a registry,
    // including an invalid token, a disconnected client or a partial setup.
    private fun showLocalDeviceManagement(host: Activity, config: SyncConfiguration, message: String) {
        val expectedAccount = config.preferences.getString("github_account_id", null)
        val expectedDevice = config.preferences.getString("device_id", null)
        val builder = AlertDialog.Builder(host).setTitle("Manage Devices")
        val body = column(host)
        body.addView(dialogIntro(host, message))
        val picker = builder.setView(scroll(host, body))
            .setNegativeButton("Close", null).create()
        val hasLocalSession = config.active() || listOf(
            "sync_transport", "github_token", "github_account_id", "github_login",
            "secret", "github_pending_token", "github_pending_client", "github_refresh_token",
            "github_client_id", "session", "oauth_pending", "configured", "email"
        ).any(config.preferences::contains)
        val state = when {
            config.isDeviceRevoked() -> "Disconnected"
            config.active() -> "Local sync session"
            hasLocalSession -> "Setup pending"
            else -> "Not connected"
        }
        val action: (() -> Unit)? = if (hasLocalSession) {
            { confirmLocalDeviceDisconnect(host, config, picker, expectedAccount, expectedDevice) }
        } else null
        try {
            body.addView(deviceRow(host,
                SyncDeviceRegistry.displayName(config.deviceName) + " (This device)", state, action))
        } catch (_: DeviceControlLayoutException) {
            showDeviceControlsUnavailable(host)
            return
        }
        picker.show()
    }

    private fun showDeviceManagement() {
        val host = requireActivity()
        val config = SyncConfiguration(host)
        if (!config.active()) {
            showLocalDeviceManagement(host, config, "Connect GitHub to view other devices.")
            return
        }
        val currentId = config.deviceId
        val accountId = config.preferences.getString("github_account_id", null)
        lifecycleScope.launch {
            val progress = showSyncProgress()
            try {
                val devices = withContext(Dispatchers.IO) {
                    val store = GithubBackupStore(GithubOAuthSession.accessToken(config),
                        config.preferences.getString("github_login", null)
                            ?: error("Missing GitHub login"),
                        deviceName = config.deviceName, deviceId = currentId,
                        recoverUnauthorized = { rejected -> GithubOAuthSession.recoverAfter401(config, rejected) })
                    store.devices(SyncCipher.saved(config))
                }
                progress.dialog.dismiss()
                if (!isAdded || config.deviceId != currentId ||
                    config.preferences.getString("github_account_id", null) != accountId) return@launch
                val selfRevoked = config.isDeviceRevoked() ||
                    devices.any { it.id == currentId && it.revoked }
                val rows = devices.toMutableList()
                if (rows.none { it.id == currentId })
                    rows.add(0, SyncDevice(currentId, SyncDeviceRegistry.displayName(config.deviceName),
                        registered = false, revoked = selfRevoked))
                val builder = AlertDialog.Builder(host).setTitle("Manage Devices")
                val body = column(host)
                body.addView(dialogIntro(host,
                    "Last data upload, not live presence. Disconnection stops updated " +
                    "SyncCS clients; it does not revoke GitHub authorization or erase device data."))
                val picker = builder.setView(scroll(host, body))
                    .setNegativeButton("Close", null).create()
                val formatter = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss z",
                    java.util.Locale.getDefault())
                for (device in rows.sortedWith(compareBy<SyncDevice> { it.id != currentId }
                    .thenBy { it.revoked }.thenByDescending { it.lastUpload })) {
                    val isCurrent = device.id == currentId
                    val title = device.name + if (isCurrent) " (This device)" else ""
                    val state = when {
                        device.revoked || (isCurrent && selfRevoked) -> "Disconnected"
                        !device.registered -> "Not registered with this version"
                        else -> "Registered"
                    }
                    val last = if (device.lastUpload > 0L)
                        formatter.format(java.util.Date(device.lastUpload)) else "No upload recorded"
                    val subtitle = "$state · Last data upload: $last"
                    val canRevoke = !selfRevoked && !device.revoked
                    val action: (() -> Unit)? = when {
                        canRevoke -> {
                            {
                                val confirmation = AlertDialog.Builder(host)
                                    .setTitle("Disconnect ${device.name}?")
                                    .setMessage("This records a disconnection in the encrypted GitHub " +
                                        "device registry. It does not delete CloudStream data or revoke " +
                                        "GitHub credentials. Updated clients stop syncing when they " +
                                        "observe it; older clients must be updated.")
                                    .setPositiveButton("Disconnect") { _, _ ->
                                        picker.dismiss()
                                        lifecycleScope.launch {
                                            val operation = showSyncProgress()
                                            try {
                                                check(config.active() && config.deviceId == currentId &&
                                                    config.preferences.getString("github_account_id", null) == accountId) {
                                                    "Sync account changed. Reload the device list."
                                                }
                                                withContext(Dispatchers.IO) {
                                                    SyncCoordinator.revokeDevice(host.applicationContext, device.id, accountId, currentId)
                                                }
                                                operation.dialog.dismiss()
                                                statusLabel?.text = statusText(config)
                                                showDeviceManagement()
                                            } catch (cancel: CancellationException) {
                                                operation.dialog.dismiss()
                                                throw cancel
                                            } catch (error: Exception) {
                                                operation.dialog.dismiss()
                                                if (isAdded) AlertDialog.Builder(host)
                                                    .setTitle("Disconnection not confirmed")
                                                    .setMessage(error.message.orEmpty().take(300))
                                                    .setPositiveButton("Close", null).show()
                                            }
                                        }
                                    }
                                    .setNegativeButton("Cancel", null)
                                if (isCurrent) confirmation.setNeutralButton("Local only") { _, _ ->
                                    confirmLocalDeviceDisconnect(host, config, picker, accountId, currentId)
                                }
                                confirmation.show()
                            }
                        }
                        isCurrent -> {
                            { confirmLocalDeviceDisconnect(host, config, picker, accountId, currentId) }
                        }
                        else -> null
                    }
                    body.addView(deviceRow(host, title, subtitle, action))
                }
                picker.show()
            } catch (cancel: CancellationException) {
                progress.dialog.dismiss()
                throw cancel
            } catch (_: DeviceControlLayoutException) {
                progress.dialog.dismiss()
                if (isAdded) showDeviceControlsUnavailable(host)
            } catch (error: Exception) {
                progress.dialog.dismiss()
                if (isAdded && config.deviceId == currentId &&
                    config.preferences.getString("github_account_id", null) == accountId) {
                    showLocalDeviceManagement(host, config,
                        "Device list unavailable: " + error.message.orEmpty().take(300))
                }
            }
        }
    }

    /** Rounded diagonal pushpin vector; no bitmap, emoji or platform button. */
    private class BackupPinIcon(private val iconColor: Int, private val pinned: Boolean,
                                private val iconSize: Int) : Drawable() {
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = iconColor
            strokeWidth = 1.65f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val pin = Path().apply {
            moveTo(7f, 3.6f)
            lineTo(17f, 3.6f)
            quadTo(18f, 3.6f, 18f, 4.6f)
            lineTo(18f, 5.4f)
            quadTo(18f, 6.4f, 17f, 6.4f)
            lineTo(15.8f, 6.4f)
            lineTo(15.8f, 11.5f)
            lineTo(18.6f, 14.3f)
            quadTo(19f, 14.7f, 19f, 15.2f)
            lineTo(19f, 16f)
            lineTo(5f, 16f)
            lineTo(5f, 15.2f)
            quadTo(5f, 14.7f, 5.4f, 14.3f)
            lineTo(8.2f, 11.5f)
            lineTo(8.2f, 6.4f)
            lineTo(7f, 6.4f)
            quadTo(6f, 6.4f, 6f, 5.4f)
            lineTo(6f, 4.6f)
            quadTo(6f, 3.6f, 7f, 3.6f)
            close()
        }
        override fun draw(canvas: Canvas) {
            if (bounds.isEmpty) return
            val scale = minOf(bounds.width(), bounds.height()) / 24f
            val saved = canvas.save()
            canvas.translate(bounds.exactCenterX() - 12f * scale, bounds.exactCenterY() - 12f * scale)
            canvas.scale(scale, scale)
            canvas.rotate(45f, 12f, 12f)
            pen.style = if (pinned) Paint.Style.FILL_AND_STROKE else Paint.Style.STROKE
            canvas.drawPath(pin, pen)
            pen.style = Paint.Style.STROKE
            canvas.drawLine(12f, 16f, 12f, 22f, pen)
            canvas.restoreToCount(saved)
        }
        override fun setAlpha(alpha: Int) { pen.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: ColorFilter?) {
            pen.colorFilter = colorFilter; invalidateSelf()
        }
        @Suppress("DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        override fun getIntrinsicWidth(): Int = iconSize
        override fun getIntrinsicHeight(): Int = iconSize
    }

    /** Same 48dp pin target, with an on-demand native themed progress ring.
     * No separate animation, timer or loading request; detach stops the drawable. */
    private class BackupPinControl(context: Context, val button: ImageButton,
                                   private val ringSize: Int) : FrameLayout(context) {
        init {
            addView(button, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }

        fun showLoading() {
            if (childCount != 1) return
            addView(ProgressBar(context).apply {
                isIndeterminate = true
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(ringSize, ringSize, Gravity.CENTER))
        }
    }

    private fun backupHistoryRow(context: Context, row: GithubBackupStore.HistoryRow,
                                 canChangePin: Boolean, pinsKnown: Boolean, restore: () -> Unit,
                                 togglePin: () -> Unit): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val item = row.revision
            val title = "GitHub revision · " + displayBackupTime(item.timestamp)
            val subtitle = if (item.summary == "SyncCS user backup")
                "Restore point · " + item.id.take(12) else item.summary.take(100)
            addView(settingRow(context, title, subtitle) { restore() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            // Do not draw an unpinned state when the server tag listing failed.
            if (pinsKnown) {
                val pin = ImageButton(context).apply {
                    val ripple = TypedValue()
                    if (context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless,
                            ripple, true) && ripple.resourceId != 0) {
                        setBackgroundResource(ripple.resourceId)
                    } else background = null
                    setImageDrawable(BackupPinIcon(TextView(context).currentTextColor,
                        row.pinned, dp(context, 24)))
                    scaleType = android.widget.ImageView.ScaleType.CENTER
                    contentDescription = (if (row.pinned) "Unpin" else "Pin") + " backup " + item.id.take(12)
                    isEnabled = canChangePin
                    isFocusable = canChangePin
                    setOnClickListener { if (canChangePin) togglePin() }
                    alpha = if (canChangePin) 1f else 0.45f
                }
                addView(BackupPinControl(context, pin, dp(context, 40)),
                    LinearLayout.LayoutParams(dp(context, 48), dp(context, 48))
                        .apply { marginEnd = dp(context, 4) })
            }
        }

    private fun showBackupHistory() {
        val host = requireActivity()
        if (LocalSyncJournal.pending(host)) {
            AlertDialog.Builder(host).setTitle("Local rollback pending")
                .setMessage("Finish the previous local rollback before selecting another backup.")
                .setPositiveButton("Close", null).show()
            return
        }
        val config = SyncConfiguration(host)
        lifecycleScope.launch {
            val progress = showSyncProgress("Loading backups...")
            try {
                val local = withContext(Dispatchers.IO) { LocalOriginalBackup.list(host) }
                var historyError: String? = null
                var pinError: String? = null
                var remote = emptyList<GithubBackupStore.Revision>()
                var manual = emptyList<GithubBackupStore.Revision>()
                val expectedAccount = config.preferences.getString("github_account_id", null)
                val expectedDevice = if (config.active()) config.deviceId else null
                if (config.active()) {
                    withContext(Dispatchers.IO) {
                        try {
                            val store = GithubBackupStore(
                                GithubOAuthSession.accessToken(config),
                                config.preferences.getString("github_login", null)
                                    ?: error("Missing GitHub account"),
                                deviceName = config.deviceName, deviceId = config.deviceId,
                                recoverUnauthorized = { rejected ->
                                    GithubOAuthSession.recoverAfter401(config, rejected)
                                })
                            val branch = store.backupHistoryBranch(SyncCipher.saved(config))
                            try {
                                remote = store.history(branch, 30)
                                    .filter { it.summary.startsWith("SyncCS ") &&
                                        !it.summary.startsWith("SyncCS device registration") &&
                                        !it.summary.startsWith("SyncCS device disconnection") }
                            } catch (error: Exception) {
                                historyError = error.message ?: error.javaClass.simpleName
                            }
                            try {
                                manual = store.manualBackups()
                            } catch (error: Exception) {
                                pinError = error.message ?: error.javaClass.simpleName
                            }
                        } catch (error: Exception) {
                            historyError = error.message ?: error.javaClass.simpleName
                            pinError = historyError
                        }
                    }
                }
                progress.dialog.dismiss()
                if (!isAdded || config.preferences.getString("github_account_id", null) != expectedAccount ||
                    (expectedDevice != null && config.deviceId != expectedDevice)) return@launch
                val body = column(host)
                val picker = AlertDialog.Builder(host)
                    .setTitle("Choose backup to restore")
                    .setView(scroll(host, body))
                    .setNegativeButton("Close", null).create()
                fun heading(title: String) {
                    body.addView(secondary(host, title).apply {
                        setPadding(dp(host, 12), dp(host, 14), 0, dp(host, 4))
                    })
                }
                heading("DEVICE ORIGINAL BACKUPS")
                if (local.isEmpty()) {
                    body.addView(secondary(host, "No original backup on this device."))
                } else {
                    val formatter = java.text.SimpleDateFormat(
                        "yyyy-MM-dd HH:mm:ss z", java.util.Locale.getDefault())
                    local.forEach { entry ->
                        val date = formatter.format(java.util.Date(entry.created))
                        body.addView(settingRow(host,
                            "Original device backup · $date",
                            if (entry.complete) "Encrypted settings, profiles and archived .cs3 files"
                            else "Older encrypted original · plugin binaries may be unavailable"
                        ) {
                            picker.dismiss()
                            confirmOriginalRestore(entry)
                        })
                    }
                }
                heading("GITHUB BACKUP HISTORY")
                if (!config.active()) {
                    body.addView(secondary(host, "Connect GitHub to browse revisions."))
                } else {
                    historyError?.let { body.addView(secondary(host, "GitHub history unavailable: " + it.take(160))) }
                    pinError?.let { body.addView(secondary(host, "Backup pins unavailable: " + it.take(160))) }
                    // This dialog owns the already-loaded history. Pin operations
                    // update only these rows; never reopen/download the backup list.
                    val rowsBody = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
                    val pinStatus = secondary(host, "").apply { visibility = View.GONE }
                    body.addView(pinStatus)
                    body.addView(rowsBody)
                    var pinsKnown = pinError == null
                    var pinBusy = false

                    fun sessionMatches(): Boolean = config.active() &&
                        config.preferences.getString("github_account_id", null) == expectedAccount &&
                        config.deviceId == expectedDevice

                    fun canChangePins(): Boolean = pinsKnown && !pinBusy && expectedAccount != null &&
                        expectedDevice != null && sessionMatches() &&
                        !SyncAuthGuard.needsReauthentication(config) &&
                        !config.preferences.getBoolean("github_recovery_in_progress", false)

                    fun renderRows(focusId: String? = null) {
                        rowsBody.removeAllViews()
                        val rows = mergeBackupHistory(remote, manual)
                        if (rows.isEmpty() && historyError == null && pinError == null) {
                            rowsBody.addView(secondary(host, "No SyncCS backup revisions in the latest 30 commits."))
                        }
                        var firstPin: ImageButton? = null
                        var focusPin: ImageButton? = null
                        val pinControls = linkedMapOf<String, BackupPinControl>()
                        rows.forEach { row ->
                            val rowView = backupHistoryRow(host, row, canChangePins(), pinsKnown, restore = {
                                if (!pinBusy) {
                                    if (sessionMatches()) {
                                        picker.dismiss()
                                        confirmGithubRestore(row.revision)
                                    } else picker.dismiss()
                                }
                            }, togglePin = {
                                val account = expectedAccount
                                val device = expectedDevice
                                if (canChangePins() && account != null && device != null) {
                                    pinBusy = true
                                    pinStatus.visibility = View.GONE
                                    var restorePinFocus = false
                                    // Prevent a second touch/DPAD activation while this
                                    // ref mutation is pending. The dialog stays open.
                                    for ((revision, control) in pinControls) {
                                        if (control.button.hasFocus()) restorePinFocus = true
                                        control.button.isEnabled = false
                                        // Keep every original pin visible at its normal opacity;
                                        // only the revision being changed displays a ring.
                                        if (revision == row.revision.id) control.showLoading()
                                    }
                                    lifecycleScope.launch {
                                        var failure: String? = null
                                        try {
                                            val result = withContext(Dispatchers.IO) {
                                                SyncCoordinator.setBackupPinned(host.applicationContext,
                                                    row.revision.id, !row.pinned, account, device)
                                            }
                                            if (result.pins != null) {
                                                manual = result.pins
                                            } else {
                                                // Tag mutation outcome could not be verified.
                                                // Keep the last list but hide unknown pin icons.
                                                pinsKnown = false
                                            }
                                            failure = result.error
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (error: Exception) {
                                            // Failed before any tag write: retain prior rows.
                                            failure = error.message ?: error.javaClass.simpleName
                                        } finally {
                                            pinBusy = false
                                            if (isAdded && picker.isShowing) {
                                                if (sessionMatches()) {
                                                    if (failure != null) {
                                                        pinStatus.text = "Backup pin not confirmed: " + failure.take(160)
                                                        pinStatus.visibility = View.VISIBLE
                                                        Toast.makeText(host, "Backup pin not confirmed", Toast.LENGTH_SHORT).show()
                                                    }
                                                    renderRows(if (restorePinFocus) row.revision.id else null)
                                                } else picker.dismiss()
                                            }
                                        }
                                    }
                                }
                            })
                            rowsBody.addView(rowView)
                            val control = rowView.getChildAt(1) as? BackupPinControl
                            if (control != null) {
                                pinControls[row.revision.id] = control
                                val pin = control.button
                                if (firstPin == null) firstPin = pin
                                if (row.revision.id == focusId) focusPin = pin
                            }
                        }
                        // Keyboard/TV focus follows the same revision when it moves.
                        if (focusId != null) (focusPin ?: firstPin)?.requestFocus()
                    }
                    renderRows()
                }
                picker.show()
            } catch (cancelled: CancellationException) {
                progress.dialog.dismiss()
                throw cancelled
            } catch (error: Exception) {
                progress.dialog.dismiss()
                AlertDialog.Builder(host).setTitle("Backup list unavailable")
                    .setMessage(error.message.orEmpty().take(300))
                    .setPositiveButton("Close", null).show()
            }
        }
    }

    private fun confirmOriginalRestore(entry: LocalOriginalBackup.Entry) {
        val host = requireActivity()
        AlertDialog.Builder(host)
            .setTitle("Restore original device backup?")
            .setMessage("Restore this device's pre-sync profiles, watch history, preferences " +
                "and original plugins. GitHub backups will NOT be changed. " +
                "SyncCS will disconnect this device afterward so the restored old data " +
                "cannot be automatically uploaded to GitHub.\n\n" +
                if (!entry.complete) "This older backup does not contain plugin archives. " +
                    "If required binaries are unavailable, restoration will stop without changes."
                else "The current device state will be saved to a rollback journal first.")
            .setPositiveButton("Restore original") { _, _ ->
                lifecycleScope.launch {
                    val progress = showSyncProgress()
                    try {
                        val result = withContext(Dispatchers.IO) {
                            SyncCoordinator.restoreOriginal(host.applicationContext, host, entry)
                        }
                        progress.dialog.dismiss()
                        statusLabel?.text = result
                        AlertDialog.Builder(host).setTitle("Original backup restored")
                            .setMessage(result + "\n\nRestart CloudStream to reload the restored plugins.")
                            .setPositiveButton("Restart") { _, _ ->
                                restartCloudStreamAfterFirstSignIn(host)
                            }
                            .setNegativeButton("Later", null).show()
                    } catch (error: Exception) {
                        progress.dialog.dismiss()
                        AlertDialog.Builder(host).setTitle("Original restore failed")
                            .setMessage((error.message ?: error.javaClass.simpleName).take(350) +
                                "\nGitHub history was not changed. If local rollback failed, " +
                                "SyncCS will block normal syncing.")
                            .setPositiveButton("Close", null).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun confirmGithubRestore(selected: GithubBackupStore.Revision) {
        val host = requireActivity()
        val config = SyncConfiguration(host)
        AlertDialog.Builder(host)
            .setTitle("Restore this GitHub revision?")
            .setMessage("This creates a NEW Git commit preserving full history, " +
                "increments recovery generation, and replaces synchronized settings. " +
                "Other devices must reconnect before uploading. " +
                "Revision: " + selected.id.take(12))
            .setPositiveButton("Restore") { _, _ ->
                lifecycleScope.launch {
                    val progress = showSyncProgress()
                    try {
                        val result = withContext(Dispatchers.IO) {
                            config.requireSyncDeviceActive()
                            check(config.preferences.edit()
                                .putBoolean("github_recovery_in_progress", true).commit())
                            try {
                                val store = GithubBackupStore(
                                    GithubOAuthSession.accessToken(config),
                                    config.preferences.getString("github_login", null)
                                        ?: error("Missing GitHub login"),
                                    deviceName = config.deviceName, deviceId = config.deviceId,
                                recoverUnauthorized = { rejected ->
                                    GithubOAuthSession.recoverAfter401(config, rejected)
                                })
                                val cipher = SyncCipher.saved(config)
                                val current = store.current(cipher)
                                    ?: error("No current GitHub backup.")
                                val newRevision = store.rollback(current, selected.id, cipher)
                                // This revision starts a new recovery generation.
                                // Old local baselines cannot be used for CAS deltas.
                                SyncBaselineStore.reset(host.applicationContext)
                                val editor = config.preferences.edit()
                                    .putInt("github_generation", current.generation + 1)
                                    .putString("github_base_revision", newRevision)
                                for (key in listOf("base", "remote_cursor", "remote_versions",
                                    "profile_baseline", "profile_remote_snapshot",
                                    "plugin_baseline", "plugin_remote_snapshot",
                                    "pending_plugins", "list_baselines", "pending_conflicts"
                                )) editor.remove(key)
                                for (key in config.preferences.all.keys) {
                                    if (key.startsWith("modified/") || key.startsWith(SyncWatchChange.MARKER_PREFIX)) editor.remove(key)
                                }
                                check(editor.commit())
                            } finally {
                                config.preferences.edit().remove("github_recovery_in_progress").commit()
                            }
                            SyncCoordinator.synchronize(host.applicationContext, host)
                        }
                        finishSyncProgress(progress, result)
                    } catch (error: Exception) {
                        progress.dialog.dismiss()
                        AlertDialog.Builder(host).setTitle("GitHub recovery not completed")
                            .setMessage(error.message.orEmpty().take(300))
                            .setPositiveButton("Close", null).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun showAccountDialog() {
        if (accountDialog?.isShowing == true) return
        val context = requireContext()
        if (LocalSyncJournal.pending(context)) {
            AlertDialog.Builder(context).setTitle("Local rollback pending")
                .setMessage("Finish recovering the previous local restore before linking an account.")
                .setPositiveButton("Close", null).show()
            return
        }
        val config = SyncConfiguration(context)
        val body = column(context)
        body.addView(secondary(context,
            "Direct GitHub backup · Your account owns a private repository. " +
            "Use the Client ID of a GitHub OAuth App with Device Flow enabled. " +
            "Authorization requests repository access; only use an app you trust."))
        val clientId = labeledField(context, body,
            "GitHub OAuth App Client ID", "Client ID",
            config.preferences.getString("github_client_id", "") ?: "")
        val recovery = labeledField(context, body,
            "Backup recovery passphrase", "At least 12 characters",
            kind = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            revealToggle = true)
        val device = labeledField(context, body,
            "Device name", "Device name", config.deviceName, done = true)
        val feedback = secondary(context, "").apply {
            visibility = View.GONE
            setPadding(0, dp(context, 12), 0, 0)
        }
        body.addView(feedback)
        val deviceCode = TextView(context).apply {
            textSize = 36f
            setTextColor(Color.rgb(229, 57, 53))
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            letterSpacing = 0.08f
            setPadding(0, dp(context, 16), 0, dp(context, 12))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            contentDescription = "GitHub authorization code. Tap to copy."
            setOnClickListener {
                val code = text.toString()
                if (code.isNotBlank()) {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
                        as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("GitHub device code", code))
                    com.lagradost.cloudstream3.CommonActivity.showToast("GitHub code copied", Toast.LENGTH_SHORT)
                }
            }
        }
        body.addView(deviceCode)
        val accountScroll = scroll(context, body)
        val dialog = AlertDialog.Builder(context)
            .setTitle("SyncCS · GitHub direct")
            .setView(accountScroll)
            .setPositiveButton("Connect GitHub", null)
            .setNegativeButton("Cancel", null).create()

        dialog.setOnShowListener {
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)
            val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            button.setOnClickListener {
                if (githubLoginJob?.isActive == true) return@setOnClickListener
                val client = clientId.text.toString().trim()
                val phrase = recovery.text.toString()
                val name = device.text.toString().trim().ifBlank { Build.MODEL }
                if (!client.matches(Regex("[A-Za-z0-9_.-]{8,80}")) || phrase.length < 12) {
                    feedback.text = "Enter your GitHub OAuth App Client ID and a recovery passphrase of 12+ characters."
                    feedback.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                button.isEnabled = false
                val host = requireActivity()
                val firstConnection = !config.active()
                feedback.visibility = View.VISIBLE
                githubLoginJob = lifecycleScope.launch {
                    var authStep = "pending-token"
                    try {
                        val savedToken = withContext(Dispatchers.IO) {
                            GithubAuthFlow.pending(config, client)
                        }
                        val credential = if (savedToken != null) {

                            feedback.text = "Resuming GitHub setup with saved authorization..."
                            savedToken
                        } else {
                            authStep = "device-code"

                            val challenge = withContext(Dispatchers.IO) {
                                GithubAuthFlow.retry("device-code") {
                                    GithubDeviceCode.begin(client)
                                }
                            }

                            deviceCode.text = challenge.userCode
                            deviceCode.visibility = View.VISIBLE
                            feedback.text = "Enter this code at " + challenge.verification +
                                ". Tap the red code to copy it. " +
                                "On Android TV, use a phone or computer."
                            accountScroll.post { accountScroll.fullScroll(View.FOCUS_DOWN) }
                            try {
                                host.startActivity(Intent(Intent.ACTION_VIEW,
                                    Uri.parse(challenge.verification)))
                            } catch (_: Exception) {
                                feedback.text = "Open " + challenge.verification +
                                    " on a browser and enter the red code above."
                            }
                            authStep = "access-token"

                            var token: GithubDeviceCode.Credential? = null
                            var interval = challenge.pollSeconds
                            withTimeout(challenge.expiresSeconds * 1000L) {
                                while (token == null) {
                                    delay(interval * 1000L)
                                    try {
                                        token = withContext(Dispatchers.IO) {
                                            GithubAuthFlow.retry("access-token") {
                                                GithubDeviceCode.poll(client, challenge)
                                            }.also { issued ->
                                                // Persist on the IO thread before resuming the UI
                                                // coroutine, even if the Activity is then closed.
                                                if (issued != null) {
                                                    GithubAuthFlow.save(config, client, issued)
                                                }
                                            }
                                        }
                                    } catch (slow: java.io.IOException) {
                                        if (slow.message?.contains("slower polling") == true) {
                                            interval += 5
                                        } else throw slow
                                    }
                                }
                            }

                            token ?: error("GitHub authorization did not complete.")
                        }
                        val accessToken = credential.access
                        feedback.text = "GitHub authorized. Returning to CloudStream..."
                        returnToCloudStreamAfterAuthorization(host)
                        authStep = "account-profile"

                        val profile = withContext(Dispatchers.IO) {
                            GithubAuthFlow.retry("account-profile") {
                                GithubDeviceCode.profile(accessToken)
                            }
                        }

                        val previous = config.preferences.getString("github_account_id", null)
                        if (previous != null && previous != profile.id) {
                            withContext(Dispatchers.IO) { GithubAuthFlow.clear(config) }
                            error("Different GitHub account: disconnect the current device first.")
                        }
                        feedback.text = "Verifying private repository and recovery key..."
                        // No active token, sync secret or upload before backup verification.
                        authStep = "backup-verification"

                        val verifiedCipher = withContext(Dispatchers.IO) {
                            SyncCipher.derive(phrase, "https://api.github.com", profile.id)
                        }
                        val (existingBackup, oldFormat) = withContext(Dispatchers.IO) {
                            GithubAuthFlow.retry("backup-verification") {
                                try {
                                    GithubBackupStore(accessToken, profile.login)
                                        .current(verifiedCipher) to false
                                } catch (_: GithubBackupStore.OldFormat) {
                                    null to true
                                }
                            }
                        }

                        val replaceDeviceIdentity =
                            existingBackup?.devices?.isRevoked(config.deviceId) == true ||
                                config.isDeviceRevoked(profile.id)
                        if (replaceDeviceIdentity) {
                            val approved = suspendCancellableCoroutine<Boolean> { continuation ->
                                val confirmation = AlertDialog.Builder(host)
                                    .setTitle("Re-link this disconnected device?")
                                    .setMessage("This device was disconnected. Re-linking registers " +
                                        "a new device identity with the same GitHub account. The old " +
                                        "identity remains disconnected. Continue only if you intend " +
                                        "this device to resume normal synchronization.")
                                    .setPositiveButton("Re-link as new device") { _, _ ->
                                        if (continuation.isActive) continuation.resume(true)
                                    }
                                    .setNegativeButton("Cancel") { _, _ ->
                                        if (continuation.isActive) continuation.resume(false)
                                    }
                                    .setOnCancelListener {
                                        if (continuation.isActive) continuation.resume(false)
                                    }.create()
                                continuation.invokeOnCancellation { confirmation.dismiss() }
                                confirmation.show()
                            }
                            check(approved) { "Re-link canceled. Device remains disconnected." }
                        }

                        val createFirst = if (existingBackup == null) {
                            suspendCancellableCoroutine<Boolean> { continuation ->
                                val approval = AlertDialog.Builder(host)
                                    .setTitle(if (oldFormat) "Replace legacy backup with v3?"
                                        else "Create initial GitHub backup?")
                                    .setMessage((if (oldFormat)
                                        "An old SyncCS v2 backup exists. It will NOT be read " +
                                        "or migrated. This creates a NEW v3 backup from this " +
                                        "device in a new Git commit. "
                                        else "No completed cloud backup exists. ") +
                                        "Only continue on the SOURCE device whose settings " +
                                        "and watch history are the intended new master. " +
                                        "Other devices must reconnect to the new backup.")
                                    .setPositiveButton("Use this device as source") { _, _ ->
                                        if (continuation.isActive) continuation.resume(true)
                                    }
                                    .setNegativeButton("Cancel") { _, _ ->
                                        if (continuation.isActive) continuation.resume(false)
                                    }
                                    .setOnCancelListener {
                                        if (continuation.isActive) continuation.resume(false)
                                    }.create()
                                continuation.invokeOnCancellation { approval.dismiss() }
                                approval.show()
                            }
                        } else false
                        check(existingBackup != null || createFirst) {
                            "Initial GitHub backup canceled; no remote data modified."
                        }
                        authStep = "session-commit"
                        withContext(Dispatchers.IO) {
                            val edit = config.preferences.edit()
                                .putString("secret", verifiedCipher.encryptForLocalStorage())
                                .putString("github_token", LocalVault.encrypt(
                                    credential.access.toByteArray(Charsets.UTF_8)))
                                .putString("github_refresh_token", credential.refresh?.let {
                                    LocalVault.encrypt(it.toByteArray(Charsets.UTF_8))
                                })
                                .putLong("github_token_expires_at", credential.expiresAt)
                                .putLong("github_token_issued_at", credential.issuedAt)
                                .putLong("github_refresh_expires_at", credential.refreshExpiresAt)
                                .putString("github_account_id", profile.id)
                                .putString("github_login", profile.login)
                                .putString("github_client_id", client)
                                .putString("sync_transport", "github")
                                .putBoolean("github_initial_backup_confirmed", createFirst)
                                .putString("device_name", name)
                                .remove("account_switch_blocked")
                                .remove("github_pending_token").remove("github_pending_client")
                            if (replaceDeviceIdentity) {
                                edit.putString("device_id", java.util.UUID.randomUUID().toString())
                                    .remove("github_revoked_device_id")
                                    .remove("github_revoked_account_id")
                                    .remove("github_device_verified_revision")
                                    .remove("github_device_verified_id")
                                    .remove("github_device_verified_account")
                                    .remove("github_device_verified_name")
                            }
                            if (previous == null || oldFormat) {
                                edit.remove("base").remove("remote_cursor")
                                    .remove("remote_versions").remove("plugin_baseline")
                                    .remove("profile_baseline").remove("profile_remote_snapshot")
                                    .remove("plugin_remote_snapshot").remove("list_baselines")
                                    .remove("pending_plugins").remove("pending_conflicts")
                                for (key in config.preferences.all.keys) {
                                    if (key.startsWith("modified/") || key.startsWith(SyncWatchChange.MARKER_PREFIX)) edit.remove(key)
                                }
                            }
                            check(edit.commit()) { "Could not store GitHub session." }
                            if (previous == null || oldFormat)
                                SyncBaselineStore.reset(host.applicationContext)

                            SyncAuthGuard.clearAfterLogin(config)
                        }

                        authStep = "first-sync"
                        val progress = showSyncProgress()
                        try {
                            val report = withContext(Dispatchers.IO) {
                                SyncCoordinator.synchronize(host.applicationContext, host)
                            }
                            if (finishSyncProgress(progress, report, firstConnection)) {
                                if (firstConnection && restartCloudStreamAfterFirstSignIn(host)) {
                                    return@launch
                                }
                                progress.dialog.dismiss()
                                if (dialog.isShowing) dialog.dismiss()
                                if (isAdded) dismissAllowingStateLoss()
                            } else {
                                feedback.text = "Connection established, but initial sync is incomplete. " +
                                    "Do not use automatic sync until the error is resolved."
                            }
                        } finally {
                            if (progress.dialog.isShowing) progress.dialog.dismiss()
                        }
                    } catch (timeout: TimeoutCancellationException) {

                        if (dialog.isShowing) feedback.text = "GitHub device authorization expired."
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        val code = GithubAuthFlow.httpCode(error)

                        if (code == 401 &&
                            authStep in setOf("account-profile", "backup-verification")) {
                            withContext(Dispatchers.IO) { GithubAuthFlow.clear(config) }

                        }
                        if (dialog.isShowing) feedback.text = "GitHub setup failed: " +
                            (error.message ?: error.javaClass.simpleName).take(220)
                    } finally {
                        if (dialog.isShowing) button.isEnabled = true
                    }
                }
            }
        }
        dialog.setOnDismissListener {
            githubLoginJob?.cancel()
            githubLoginJob = null
            if (accountDialog === dialog) accountDialog = null
        }
        accountDialog = dialog
        dialog.show()
    }

    override fun onDestroy() {
        accountDialog?.dismiss()
        accountDialog = null
        statusLabel = null
        super.onDestroy()
    }
}
