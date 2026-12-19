package com.cardboard.skybox

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.cardboard.skybox.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var selectedUri: Uri? = null

    private val pickVideoLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}
            selectedUri = uri
            binding.tvSelectedFile.text = getFileName(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Handle "Open with Cardboard Skybox" from Gallery / File Manager
        if (intent?.action == Intent.ACTION_VIEW && intent.data != null) {
            selectedUri = intent.data
            binding.tvSelectedFile.text = getFileName(selectedUri!!)
        }

        binding.btnPickVideo.setOnClickListener {
            pickVideoLauncher.launch(arrayOf("video/*"))
        }

        binding.sbScreenSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = 70 + progress
                binding.tvScreenSize.text = "Cinema Screen Size: $pct%"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        binding.btnPlayVr.setOnClickListener {
            val urlText = binding.etVideoUrl.text?.toString()?.trim().orEmpty()
            val targetUri = when {
                urlText.isNotEmpty() -> urlText
                selectedUri != null -> selectedUri.toString()
                else -> {
                    Toast.makeText(this, "Pick a video file or enter a stream URL first", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
            }

            val mode = when (binding.rgMode.checkedRadioButtonId) {
                R.id.rbCinemaSbs -> VrMode.CINEMA_3D_SBS
                R.id.rbCinemaTb -> VrMode.CINEMA_3D_TB
                R.id.rbVr180 -> VrMode.VR_180_SBS
                R.id.rbVr360 -> VrMode.VR_360_MONO
                else -> VrMode.CINEMA_2D
            }

            val screenScale = (70 + binding.sbScreenSize.progress) / 100f

            val vrIntent = Intent(this, PlayerVrActivity::class.java).apply {
                putExtra("video_uri", targetUri)
                putExtra("vr_mode", mode.name)
                putExtra("theater_room", binding.swTheaterRoom.isChecked)
                putExtra("distortion", binding.swDistortion.isChecked)
                putExtra("screen_scale", screenScale)
            }
            startActivity(vrIntent)
        }
    }

    private fun getFileName(uri: Uri): String {
        var name = uri.lastPathSegment ?: "Selected Video"
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                name = cursor.getString(idx)
            }
        }
        return name
    }
}
