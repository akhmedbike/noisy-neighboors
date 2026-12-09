package com.nightwatch.noise.ui

import com.nightwatch.noise.util.interfaceText
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import com.nightwatch.noise.App
import com.nightwatch.noise.core.Settings
import com.nightwatch.noise.recorder.CameraFraming
import com.nightwatch.noise.recorder.CameraPlan
import com.nightwatch.noise.recorder.CameraPlanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun CameraFramingDialog(settings: Settings, onClose: () -> Unit) {
    val context = LocalContext.current
    val framing = App.graph(context).cameraFraming
    val plan by produceState<Result<CameraPlan>?>(null, settings.cameraFacing, settings.videoRotation) {
        value = withContext(Dispatchers.IO) {
            runCatching { CameraPlanner.plan(context, settings.cameraFacing, settings.videoRotation) }
        }
    }

    Dialog(onDismissRequest = onClose) {
        Surface(shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(interfaceText("Camera preview", "Превью камеры"), style = MaterialTheme.typography.titleLarge)
                val camera = plan?.getOrNull()
                when {
                    camera != null -> CameraFramingImage(framing, camera)
                    plan == null -> CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
                    else -> Text(interfaceText("Camera unavailable", "Камера недоступна"), color = MaterialTheme.colorScheme.error)
                }
                TextButton(onClick = onClose, modifier = Modifier.align(Alignment.End)) { Text(interfaceText("Close", "Закрыть")) }
            }
        }
    }
}

@Composable
private fun CameraFramingImage(framing: CameraFraming, plan: CameraPlan) {
    var ready by remember(plan) { mutableStateOf(false) }
    var failed by remember(plan) { mutableStateOf(false) }
    val aspectRatio = plan.outputWidth.toFloat() / plan.outputHeight

    BoxWithConstraints(Modifier.fillMaxWidth().heightIn(max = 480.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier.width(minOf(maxWidth, maxHeight * aspectRatio)).aspectRatio(aspectRatio)
                .clip(RoundedCornerShape(12.dp)).background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(
                modifier = Modifier.matchParentSize(),
                factory = { context ->
                    TextureView(context).apply {
                        contentDescription = interfaceText("Camera image", "Кадр камеры")
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            private var display: CameraFraming.Display? = null

                            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                                texture.setDefaultBufferSize(plan.outputWidth, plan.outputHeight)
                                display = framing.show(texture, plan) { post { failed = true } }
                            }

                            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
                                texture.setDefaultBufferSize(plan.outputWidth, plan.outputHeight)
                            }

                            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
                                ready = true
                            }

                            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                                val current = display ?: return true
                                framing.close(current)
                                display = null
                                return false // поворотный рендерер сначала закрывает EGL-поверхность
                            }
                        }
                    }
                },
            )
            if (failed) {
                Text(interfaceText("Camera unavailable", "Камера недоступна"), color = MaterialTheme.colorScheme.error, modifier = Modifier.background(Color.Black).padding(8.dp))
            } else if (!ready) {
                CircularProgressIndicator()
            }
        }
    }
}
