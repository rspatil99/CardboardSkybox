package com.cardboard.skybox

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.cardboard.skybox.databinding.ActivitySetupBinding

class SetupActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySetupBinding

    private val pickVideoLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            launchVr(videoUri = uri.toString())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySetupBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val prefs = getSharedPreferences("skybox_optics", Context.MODE_PRIVATE)
        val savedProto = runCatching {
            NetProtocol.valueOf(prefs.getString("net_proto", NetProtocol.SFTP.name) ?: NetProtocol.SFTP.name)
        }.getOrDefault(NetProtocol.SFTP)

        when (savedProto) {
            NetProtocol.SFTP -> binding.rbSftp.isChecked = true
            NetProtocol.FTP -> binding.rbFtp.isChecked = true
            NetProtocol.SMB -> binding.rbSmb.isChecked = true
            NetProtocol.HTTP -> binding.rbHttp.isChecked = true
        }

        binding.etNetHost.setText(prefs.getString("net_host", "192.168.1.10"))
        binding.etNetPort.setText(prefs.getInt("net_port", savedProto.defaultPort).toString())
        binding.etNetUser.setText(prefs.getString("net_user", "ubuntu"))
        binding.etNetPass.setText(prefs.getString("net_pass", ""))
        binding.etNetPath.setText(prefs.getString("net_path", "/home/ubuntu/Free-360-VR-Videos"))
        binding.etStreamUrl.setText(prefs.getString("last_url", ""))

        binding.rgProtocol.setOnCheckedChangeListener { _, checkedId ->
            val p = selectedProtocol(checkedId)
            binding.etNetPort.setText(p.defaultPort.toString())
        }

        binding.btnOpenVr.setOnClickListener {
            saveNetworkPrefs()
            launchVr()
        }

        binding.btnConnectNetVr.setOnClickListener {
            saveNetworkPrefs()
            launchVr(openTab = "NETWORK", autoConnectNet = true)
        }

        binding.btnPickPhoneVideo.setOnClickListener {
            saveNetworkPrefs()
            pickVideoLauncher.launch(arrayOf("video/*"))
        }

        binding.btnPlayUrlVr.setOnClickListener {
            val url = binding.etStreamUrl.text?.toString()?.trim().orEmpty()
            if (url.isEmpty()) {
                Toast.makeText(this, "Enter or paste a stream URL first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.edit().putString("last_url", url).apply()
            saveNetworkPrefs()
            launchVr(videoUri = url)
        }
    }

    private fun selectedProtocol(checkedId: Int = binding.rgProtocol.checkedRadioButtonId): NetProtocol {
        return when (checkedId) {
            R.id.rbFtp -> NetProtocol.FTP
            R.id.rbSmb -> NetProtocol.SMB
            R.id.rbHttp -> NetProtocol.HTTP
            else -> NetProtocol.SFTP
        }
    }

    private fun saveNetworkPrefs() {
        val proto = selectedProtocol()
        val host = binding.etNetHost.text?.toString()?.trim().orEmpty()
        val port = binding.etNetPort.text?.toString()?.toIntOrNull() ?: proto.defaultPort
        val user = binding.etNetUser.text?.toString()?.trim().orEmpty()
        val pass = binding.etNetPass.text?.toString().orEmpty()
        val path = binding.etNetPath.text?.toString()?.trim().orEmpty().ifEmpty { "/" }

        getSharedPreferences("skybox_optics", Context.MODE_PRIVATE).edit()
            .putString("net_proto", proto.name)
            .putString("net_host", host)
            .putInt("net_port", port)
            .putString("net_user", user)
            .putString("net_pass", pass)
            .putString("net_path", path)
            .apply()
    }

    private fun launchVr(
        openTab: String? = null,
        autoConnectNet: Boolean = false,
        videoUri: String? = null
    ) {
        val intent = Intent(this, PlayerVrActivity::class.java).apply {
            if (openTab != null) putExtra("open_tab", openTab)
            if (autoConnectNet) putExtra("auto_connect_net", true)
            if (videoUri != null) {
                putExtra("video_uri", videoUri)
                if (videoUri.startsWith("content://")) {
                    data = Uri.parse(videoUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            putExtra("start_passthrough", binding.swPassthrough.isChecked)
        }
        startActivity(intent)
    }
}
