package top.yukonga.mishka.service

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import top.yukonga.mishka.platform.ProxyServiceController

class VpnPermissionActivity : Activity() {

    private val serviceController by lazy { ProxyServiceController(this) }
    private val subscriptionId: String?
        get() = intent.getStringExtra(EXTRA_SUBSCRIPTION_ID)?.ifEmpty { null }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = subscriptionId ?: run {
            finish()
            return
        }
        if (id == ProxyServiceController.STANDALONE_ID && !serviceController.canStartStandaloneTailscale()) {
            finish()
            return
        }
        if (savedInstanceState != null) return
        val permissionIntent = VpnService.prepare(this)
        if (permissionIntent == null) {
            serviceController.startAfterVpnPermission(id)
            finish()
        } else {
            @Suppress("DEPRECATION")
            startActivityForResult(permissionIntent, VPN_REQUEST_CODE)
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != VPN_REQUEST_CODE) return
        if (resultCode == RESULT_OK) subscriptionId?.let(serviceController::startAfterVpnPermission)
        finish()
    }

    companion object {
        private const val EXTRA_SUBSCRIPTION_ID = "subscription_id"
        private const val VPN_REQUEST_CODE = 1002

        internal fun createIntent(context: Context, subscriptionId: String): Intent =
            Intent(context, VpnPermissionActivity::class.java).apply {
                putExtra(EXTRA_SUBSCRIPTION_ID, subscriptionId)
                // PendingIntent 不比较 extras，必须用 data 区分不同会话。
                data = Uri.parse("mishka-vpn-permission:$subscriptionId")
            }
    }
}
