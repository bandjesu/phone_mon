package com.phonemon.app.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.phonemon.app.PhoneMonApp
import com.phonemon.app.R
import com.phonemon.app.security.ClientCertStore
import com.phonemon.app.service.PermissionHelper
import com.phonemon.app.storage.AppConfig
import com.phonemon.app.storage.ConfigValidator
import com.phonemon.app.sync.SyncProtocol
import com.phonemon.app.sync.SyncRunner
import com.phonemon.app.sync.SyncScheduler
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class MainActivity : AppCompatActivity() {
    private lateinit var config: AppConfig
    private lateinit var certStore: ClientCertStore
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private lateinit var txtStatusSummary: TextView
    private lateinit var txtCertStatus: TextView
    private lateinit var txtPairingStatus: TextView
    private lateinit var txtResult: TextView
    private lateinit var editIngestUrl: EditText
    private lateinit var editDeviceId: EditText
    private lateinit var editDeviceLabel: EditText
    private lateinit var editReportInterval: EditText
    private lateinit var editP12Password: EditText
    private lateinit var editPairingToken: EditText
    private lateinit var checkWifiOnly: CheckBox
    private lateinit var btnPairDevice: Button
    private lateinit var btnTestConnection: Button
    private lateinit var btnSyncNow: Button

    private val pickP12 = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importP12(uri)
    }

    private val pickCa = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importCa(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        config = AppConfig(this)
        certStore = ClientCertStore(this)

        txtStatusSummary = findViewById(R.id.txtStatusSummary)
        txtCertStatus = findViewById(R.id.txtCertStatus)
        txtPairingStatus = findViewById(R.id.txtPairingStatus)
        txtResult = findViewById(R.id.txtResult)
        editIngestUrl = findViewById(R.id.editIngestUrl)
        editDeviceId = findViewById(R.id.editDeviceId)
        editDeviceLabel = findViewById(R.id.editDeviceLabel)
        editReportInterval = findViewById(R.id.editReportInterval)
        editP12Password = findViewById(R.id.editP12Password)
        editPairingToken = findViewById(R.id.editPairingToken)
        checkWifiOnly = findViewById(R.id.checkWifiOnly)
        btnPairDevice = findViewById(R.id.btnPairDevice)
        btnTestConnection = findViewById(R.id.btnTestConnection)
        btnSyncNow = findViewById(R.id.btnSyncNow)

        editIngestUrl.setText(config.ingestBaseUrl)
        editDeviceId.setText(config.deviceId)
        editDeviceLabel.setText(config.deviceLabel)
        editReportInterval.setText(config.reportIntervalMinutes.toString())
        checkWifiOnly.isChecked = config.wifiOnly

        findViewById<Button>(R.id.btnUsageAccess).setOnClickListener {
            openSettings(
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS),
                "Cannot open Usage Access settings on this device."
            )
        }
        findViewById<Button>(R.id.btnNotificationAccess).setOnClickListener {
            openSettings(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
                "Cannot open Notification Access settings on this device."
            )
        }
        findViewById<Button>(R.id.btnAccessibility).setOnClickListener {
            openSettings(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                "Cannot open Accessibility settings on this device."
            )
        }
        findViewById<Button>(R.id.btnBatteryOpt).setOnClickListener {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            openSettings(
                intent,
                "Cannot open battery optimization settings on this device."
            )
        }

        findViewById<Button>(R.id.btnSaveConfig).setOnClickListener {
            val urlValidation = ConfigValidator.validateIngestBaseUrl(editIngestUrl.text.toString())
            if (urlValidation is ConfigValidator.ValidationResult.Invalid) {
                txtResult.text = urlValidation.reason
                return@setOnClickListener
            }
            val deviceIdValidation = ConfigValidator.validateDeviceId(editDeviceId.text.toString())
            if (deviceIdValidation is ConfigValidator.ValidationResult.Invalid) {
                txtResult.text = deviceIdValidation.reason
                return@setOnClickListener
            }
            val intervalValidation = ConfigValidator.validateReportIntervalMinutes(editReportInterval.text.toString())
            if (intervalValidation is ConfigValidator.ValidationResult.Invalid) {
                txtResult.text = intervalValidation.reason
                return@setOnClickListener
            }

            val normalizedUrl = (urlValidation as ConfigValidator.ValidationResult.Valid).normalized
            val normalizedDeviceId = (deviceIdValidation as ConfigValidator.ValidationResult.Valid).normalized
            val normalizedInterval = (intervalValidation as ConfigValidator.ValidationResult.Valid).normalized.toInt()

            config.ingestBaseUrl = normalizedUrl
            config.deviceId = normalizedDeviceId
            config.deviceLabel = editDeviceLabel.text.toString()
            config.reportIntervalMinutes = normalizedInterval
            config.wifiOnly = checkWifiOnly.isChecked
            editIngestUrl.setText(normalizedUrl)
            editDeviceId.setText(normalizedDeviceId)
            editReportInterval.setText(normalizedInterval.toString())
            SyncScheduler.ensureScheduled(this)
            txtResult.text = "Saved settings."
        }

        findViewById<Button>(R.id.btnImportP12).setOnClickListener {
            pickP12.launch(arrayOf("application/x-pkcs12", "application/octet-stream", "*/*"))
        }
        findViewById<Button>(R.id.btnImportCa).setOnClickListener {
            pickCa.launch(arrayOf("application/x-x509-ca-cert", "application/x-pem-file", "*/*"))
        }
        findViewById<Button>(R.id.btnClearCerts).setOnClickListener {
            txtResult.text = "Deleting saved certificates..."
            ioExecutor.execute {
                val message = try {
                    certStore.clearClientCertificate()
                    certStore.clearCustomCa()
                    "Deleted saved certificates."
                } catch (e: Exception) {
                    SyncProtocol.truncateStatus("Cannot delete certificates: ${e.message ?: e.javaClass.simpleName}")
                }
                runIfActive {
                    txtResult.text = message
                    refreshStatus()
                }
            }
        }

        btnPairDevice.setOnClickListener {
            val token = editPairingToken.text.toString()
            setNetworkButtonsEnabled(false)
            txtResult.text = "Generating hardware key and pairing..."
            ioExecutor.execute {
                val res = SyncRunner.pairDevice(applicationContext, token)
                runIfActive {
                    if (res.success) {
                        editPairingToken.setText("")
                    }
                    txtResult.text = res.message
                    setNetworkButtonsEnabled(true)
                    refreshStatus()
                }
            }
        }

        btnTestConnection.setOnClickListener {
            setNetworkButtonsEnabled(false)
            txtResult.text = "Testing mTLS connection..."
            ioExecutor.execute {
                val res = SyncRunner.ping(applicationContext)
                runIfActive {
                    txtResult.text = res.message
                    setNetworkButtonsEnabled(true)
                }
            }
        }

        btnSyncNow.setOnClickListener {
            setNetworkButtonsEnabled(false)
            txtResult.text = "Collecting and uploading sessions..."
            ioExecutor.execute {
                val res = SyncRunner.syncOnce(applicationContext)
                runIfActive {
                    txtResult.text = res.message
                    setNetworkButtonsEnabled(true)
                    refreshStatus()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onDestroy() {
        ioExecutor.shutdown()
        super.onDestroy()
    }

    private fun openSettings(intent: Intent, fallbackMessage: String) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            // Some device builds omit specific Settings screens. Report the status instead of crashing.
            txtResult.text = fallbackMessage
        }
    }

    private fun setNetworkButtonsEnabled(enabled: Boolean) {
        btnPairDevice.isEnabled = enabled
        btnTestConnection.isEnabled = enabled
        btnSyncNow.isEnabled = enabled
    }

    private fun runIfActive(block: () -> Unit) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                block()
            }
        }
    }

    private fun readBoundedUriBytes(uri: Uri, maxBytes: Int = MAX_IMPORT_BYTES): ByteArray {
        val stream = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Cannot open the selected file.")
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                total += read
                if (total > maxBytes) {
                    throw IllegalArgumentException("Selected file exceeds the 256 KiB limit.")
                }
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }

    private fun importP12(uri: Uri) {
        val editable = editP12Password.text
        val pass = if (editable != null) {
            CharArray(editable.length).also { editable.getChars(0, editable.length, it, 0) }
        } else {
            CharArray(0)
        }
        txtResult.text = "Importing client certificate..."
        try {
            ioExecutor.execute {
                val resultMessage = try {
                    val bytes = readBoundedUriBytes(uri)
                    certStore.saveClientCertificate(bytes, pass)
                    null
                } catch (e: Exception) {
                    SyncProtocol.truncateStatus(
                        "Cannot import client certificate: ${e.message ?: e.javaClass.simpleName}"
                    )
                } finally {
                    pass.fill('\u0000')
                }
                runIfActive {
                    if (resultMessage == null) {
                        editP12Password.setText("")
                        txtResult.text = "Imported client certificate."
                    } else {
                        txtResult.text = resultMessage
                    }
                    refreshStatus()
                }
            }
        } catch (_: RejectedExecutionException) {
            // Clear the copied password if the activity already started shutting down its executor.
            pass.fill('\u0000')
        }
    }

    private fun importCa(uri: Uri) {
        txtResult.text = "Importing custom CA..."
        ioExecutor.execute {
            val resultMessage = try {
                val bytes = readBoundedUriBytes(uri)
                certStore.saveCustomCa(bytes)
                "Imported custom CA certificate."
            } catch (e: Exception) {
                SyncProtocol.truncateStatus(
                    "Cannot import custom CA: ${e.message ?: e.javaClass.simpleName}"
                )
            }
            runIfActive {
                txtResult.text = resultMessage
                refreshStatus()
            }
        }
    }

    private fun refreshStatus() {
        val appContext = applicationContext
        ioExecutor.execute {
            val usage = PermissionHelper.isUsageAccessGranted(appContext)
            val notif = PermissionHelper.isNotificationAccessGranted(appContext)
            val access = PermissionHelper.isAccessibilityServiceEnabled(appContext)
            val batt = PermissionHelper.isBatteryOptimizationIgnored(appContext)
            val pending = (appContext as PhoneMonApp).database.pendingCount()
            val lastStatus = config.lastSyncStatus
            val hasClientCert = certStore.hasClientCertificate()
            val hasCustomCa = certStore.hasCustomCa()

            fun mark(ok: Boolean) = if (ok) "OK" else "MISSING"
            val summaryText =
                "Usage Access: ${mark(usage)}\n" +
                "Notification Access: ${mark(notif)}\n" +
                "Accessibility (PiP): ${mark(access)}\n" +
                "Battery Optimization Ignored: ${mark(batt)}\n" +
                "Pending sessions: $pending\n" +
                "Last sync: $lastStatus"
            val certText =
                "Client certificate (.p12): ${if (hasClientCert) "Loaded" else "None"}\n" +
                "Custom CA (.pem): ${if (hasCustomCa) "Loaded" else "System CAs only"}"
            val pairText = if (config.isPaired) {
                val hw = if (config.pairedHardwareBacked) "Hardware Key" else "Software Key"
                "Hardware pairing: Paired ($hw, fp=${config.pairedKeyFingerprint})"
            } else {
                "Hardware pairing: Unpaired"
            }

            runIfActive {
                txtStatusSummary.text = summaryText
                txtCertStatus.text = certText
                txtPairingStatus.text = pairText
            }
        }
    }

    companion object {
        private const val MAX_IMPORT_BYTES = 256 * 1024
    }
}
