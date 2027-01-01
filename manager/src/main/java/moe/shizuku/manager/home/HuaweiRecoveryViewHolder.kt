package moe.shizuku.manager.home

import android.content.Context
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.HuaweiWirelessAdb
import moe.shizuku.manager.adb.LocalAdbRecoveryService
import moe.shizuku.manager.adb.WifiNetwork
import moe.shizuku.manager.databinding.HomeHuaweiRecoveryBinding
import moe.shizuku.manager.databinding.HomeItemContainerBinding
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.ktx.toHtml
import rikka.core.util.ClipboardUtils
import rikka.html.text.HtmlCompat
import rikka.recyclerview.BaseViewHolder
import rikka.recyclerview.BaseViewHolder.Creator
import rikka.shizuku.Shizuku

class HuaweiRecoveryViewHolder(binding: HomeHuaweiRecoveryBinding, root: View) :
    BaseViewHolder<Any?>(root) {

    companion object {
        private const val TAG = "HuaweiRecoveryCard"
        const val KEY_DISMISSED = "huawei_recovery_card_dismissed"

        val CREATOR = Creator<Any> { inflater: LayoutInflater, parent: ViewGroup? ->
            val outer = HomeItemContainerBinding.inflate(inflater, parent, false)
            val inner = HomeHuaweiRecoveryBinding.inflate(inflater, outer.root, true)
            HuaweiRecoveryViewHolder(inner, outer.root)
        }

        fun isDismissed(): Boolean =
            ShizukuSettings.getPreferences().getBoolean(KEY_DISMISSED, false)

        fun setDismissed(dismissed: Boolean) {
            ShizukuSettings.getPreferences().edit().putBoolean(KEY_DISMISSED, dismissed).apply()
        }

        fun shouldShow(): Boolean {
            if (!LocalAdbRecoveryService.isApplicable()) return false
            if (isDismissed()) return false
            return true
        }
    }

    private enum class CardState {
        PITCH,
        ACTIVE,
        /** On a Wi-Fi network the user has not approved yet. */
        NEEDS_TRUST,
        /** The server runs, but could not be restarted until Wi-Fi is back. */
        NO_WIFI,
        /** The server runs, but wireless debugging is not set up (yet). */
        NOT_READY,
        /** The server is down and only a start over USB helps. */
        PORT_CLOSED,
        /** The same before Android 11, where port 5555 is the only route. */
        PORT_CLOSED_LEGACY
    }

    private var state = CardState.PITCH
    private var pendingNetwork: WifiNetwork? = null

    private val titleView = binding.title
    private val textView = binding.text1
    private val lastStatusView = binding.lastStatus
    private val button1 = binding.button1
    private val button2 = binding.button2
    private val dismissView = binding.dismiss

    init {
        button1.setOnClickListener { onPrimary(it.context) }
        button2.setOnClickListener { confirmStop(it.context) }
        dismissView.setOnClickListener { onDismiss() }
    }

    private fun currentState(context: Context): CardState {
        if (!LocalAdbRecoveryService.isEnabled()) return CardState.PITCH
        val portOpen = EnvironmentUtils.getAdbTcpPort() > 0
        if (!HuaweiWirelessAdb.isApplicable()) {
            return if (portOpen) CardState.ACTIVE else CardState.PORT_CLOSED_LEGACY
        }

        val running = Shizuku.pingBinder()
        if (running && HuaweiWirelessAdb.pendingNetwork != null) return CardState.NEEDS_TRUST
        if (portOpen || (HuaweiWirelessAdb.isPaired() && HuaweiWirelessAdb.isWirelessDebuggingOn(context))) {
            return CardState.ACTIVE
        }
        if (!running) return CardState.PORT_CLOSED
        return if (HuaweiWirelessAdb.isOnWifi(context)) CardState.NOT_READY else CardState.NO_WIFI
    }

    override fun onBind() {
        super.onBind()
        state = currentState(itemView.context)
        pendingNetwork = HuaweiWirelessAdb.pendingNetwork
        // While the card asks for something it offers "Stop recovery" and can't be dismissed.
        val needsAction = state == CardState.PORT_CLOSED || state == CardState.PORT_CLOSED_LEGACY
                || state == CardState.NEEDS_TRUST
        button2.isVisible = needsAction
        dismissView.isVisible = !needsAction
        when (state) {
            CardState.PITCH -> {
                titleView.setText(R.string.home_huawei_recovery_title)
                textView.setText(R.string.home_huawei_recovery_message)
                button1.setText(R.string.home_huawei_recovery_enable)
            }
            CardState.ACTIVE -> {
                titleView.setText(R.string.home_huawei_recovery_active_title)
                textView.setText(R.string.home_huawei_recovery_active_message)
                button1.setText(R.string.home_huawei_recovery_stop)
            }
            CardState.NEEDS_TRUST -> {
                val ssid = pendingNetwork?.ssid
                titleView.setText(R.string.notification_trust_wifi_title)
                textView.text = if (ssid != null) itemView.context.getString(R.string.notification_trust_wifi_message_named, ssid)
                else itemView.context.getString(R.string.notification_trust_wifi_message)
                button1.setText(R.string.notification_trust_wifi_action)
            }
            CardState.NO_WIFI -> {
                titleView.setText(R.string.home_huawei_recovery_no_wifi_title)
                textView.setText(R.string.home_huawei_recovery_no_wifi_message)
                button1.setText(R.string.home_huawei_recovery_stop)
            }
            CardState.NOT_READY -> {
                titleView.setText(R.string.home_huawei_recovery_not_ready_title)
                textView.setText(R.string.home_huawei_recovery_not_ready_message)
                button1.setText(R.string.home_huawei_recovery_stop)
            }
            CardState.PORT_CLOSED -> {
                titleView.setText(R.string.home_huawei_recovery_port_closed_title)
                textView.setText(R.string.home_huawei_recovery_port_closed_message)
                button1.setText(R.string.home_huawei_recovery_show_command)
            }
            CardState.PORT_CLOSED_LEGACY -> {
                titleView.setText(R.string.home_huawei_recovery_port_closed_legacy_title)
                textView.setText(R.string.home_huawei_recovery_port_closed_legacy_message)
                button1.setText(R.string.home_huawei_recovery_show_command)
            }
        }
        // What recovery last did; Huawei drops app logs, so this is the only place users see it.
        val lastStatus = HuaweiWirelessAdb.lastStatus()
            .takeIf { state != CardState.PITCH && HuaweiWirelessAdb.isApplicable() }
        lastStatusView.isVisible = lastStatus != null
        if (lastStatus != null) {
            lastStatusView.text = itemView.context.getString(R.string.home_huawei_recovery_last_status, lastStatus)
        }
    }

    private fun onPrimary(context: Context) {
        // What the card showed when it was tapped, not what has become true since.
        when (state) {
            CardState.PITCH -> confirmEnable(context)
            CardState.ACTIVE, CardState.NO_WIFI, CardState.NOT_READY -> confirmStop(context)
            CardState.NEEDS_TRUST -> pendingNetwork?.let { LocalAdbRecoveryService.trust(context, it.bssid) }
            CardState.PORT_CLOSED, CardState.PORT_CLOSED_LEGACY -> showCommandDialog(context)
        }
    }

    private fun onDismiss() {
        Log.i(TAG, "user dismissed Huawei recovery card")
        setDismissed(true)
        refreshHome()
    }

    private fun confirmEnable(context: Context) {
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.home_huawei_recovery_title)
            .setMessage(R.string.home_huawei_recovery_confirm_message)
            .setPositiveButton(R.string.home_huawei_recovery_enable) { _, _ ->
                Log.i(TAG, "user enabled Huawei recovery")
                LocalAdbRecoveryService.start(context)
                refreshHome()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmStop(context: Context) {
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.home_huawei_recovery_active_title)
            .setMessage(R.string.home_huawei_recovery_disable_message)
            .setPositiveButton(R.string.home_huawei_recovery_stop) { _, _ ->
                Log.i(TAG, "user disabled Huawei recovery")
                LocalAdbRecoveryService.stop(context)
                refreshHome()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showCommandDialog(context: Context) {
        val legacy = state == CardState.PORT_CLOSED_LEGACY
        val cmd = if (legacy) Starter.adbTcpipCommand() else Starter.adbCommand
        MaterialAlertDialogBuilder(context)
            .setTitle(
                if (legacy) R.string.home_huawei_recovery_port_closed_legacy_title
                else R.string.home_huawei_recovery_port_closed_title
            )
            .setMessage(
                (if (legacy) context.getString(R.string.home_huawei_recovery_command_legacy_message, cmd)
                else context.getString(R.string.home_huawei_recovery_command_message, cmd, Starter.adbTcpipCommand()))
                    .toHtml(HtmlCompat.FROM_HTML_OPTION_TRIM_WHITESPACE)
            )
            .setPositiveButton(R.string.home_adb_dialog_view_command_copy_button) { _, _ ->
                if (ClipboardUtils.put(context, cmd)) {
                    Toast.makeText(
                        context,
                        context.getString(R.string.toast_copied_to_clipboard, cmd),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun refreshHome() {
        (bindingAdapter as? HomeAdapter)?.updateData()
    }
}
