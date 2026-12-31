package gg.ogzkl.musehand.ui

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import gg.ogzkl.musehand.pairing.*
import gg.ogzkl.musehand.ui.theme.LocalPalette
import gg.ogzkl.musehand.ui.theme.MuseDialog
import gg.ogzkl.musehand.ui.theme.MuseType
import gg.ogzkl.musehand.ui.theme.Space
import kotlinx.coroutines.*

@Composable
internal fun SetupDiagnostics() {
    val context = LocalContext.current
    var report by remember { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(refresh) {
        report = withContext(Dispatchers.IO) {
            val camera = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
            val network = context.getSystemService(ConnectivityManager::class.java)
            val internet = network?.getNetworkCapabilities(network.activeNetwork)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            val ble = runCatching {
                val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                when {
                    adapter == null -> "无蓝牙"
                    !adapter.isEnabled -> "请开启蓝牙"
                    adapter.bluetoothLeAdvertiser == null -> "不支持广播，请用扫码"
                    adapter.name.orEmpty().toByteArray().size !in 1..29 -> "蓝牙名称过长或为空，请缩短"
                    else -> "可尝试广播"
                }
            }.getOrDefault("待授权附近设备")
            val lan = runCatching { LanPairing.address() }.getOrNull()
            listOf(if (camera) "有相机" else "请用文件导入", ble,
                if (internet) "网络已验证" else "请检查互联网连接",
                if (lan == null) "未检测到局域网 IPv4" else "有局域网地址").joinToString(" · ")
        }
    }
    Text(report)
    PairKey("重新检测配对环境", { refresh++ })
}

@Composable
internal fun Invitation(code: String, cancel: () -> Unit) {
    if (code.isEmpty()) return
    val palette = LocalPalette.current
    val qrShape = RoundedCornerShape(18.dp)
    val rim = if (palette.dark) Color.White.copy(alpha = 0.08f) else palette.hairline
    MuseDialog(
        onDismissRequest = cancel,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, usePlatformDefaultWidth = false),
    ) {
        Text("无线中继码", style = MuseType.headline, color = palette.ink)
        Spacer(Modifier.height(6.dp))
        Text("仅供本人备用手机扫描，或在 Windows 助手手动输入。勿分享。", style = MuseType.note, color = palette.ink2)
        Spacer(Modifier.height(Space.m))
        val image = remember(code) {
            val grid = QRCodeWriter().encode(code, BarcodeFormat.QR_CODE, 480, 480)
            Bitmap.createBitmap(IntArray(480 * 480) {
                if (grid[it % 480, it / 480]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
            }, 480, 480, Bitmap.Config.ARGB_8888).asImageBitmap()
        }
        Box(
            Modifier
                .fillMaxWidth()
                .clip(qrShape)
                .background(Color.White, qrShape)
                .border(0.75.dp, rim, qrShape)
                .padding(10.dp),
        ) {
            Image(image, null, Modifier.fillMaxWidth().aspectRatio(1f))
        }
        Spacer(Modifier.height(Space.s))
        Text(
            code,
            Modifier
                .fillMaxWidth()
                .background(palette.key.copy(alpha = 0.72f), RoundedCornerShape(12.dp))
                .border(0.5.dp, rim, RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .clearAndSetSemantics { },
            style = MuseType.mono,
            color = palette.ink2,
        )
        Spacer(Modifier.height(Space.l))
        PairKey("取消中继", cancel)
    }
}

@Composable
internal fun HelperPairing() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var scanning by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.values.all { it }) scanning = true else message = "请允许相机和附近设备权限"
    }
    if (job == null) PairKey("作为备用手机，扫码帮助主手机配对", {
        permissions.launch(if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.CAMERA,
            Manifest.permission.BLUETOOTH_CONNECT,Manifest.permission.BLUETOOTH_ADVERTISE)
            else arrayOf(Manifest.permission.CAMERA))
    }) else PairKey("停止辅助配对", { job?.cancel() })
    if (message.isNotEmpty()) Text(message)
    if (scanning) QrCamera({ scanning=false }, { scanning=false;message=context.getString(it) }) { bytes ->
        scanning=false
        val code = bytes.decodeToString()
        bytes.fill(0)
        if (runCatching { LanPairing.parse(code) }.isFailure) {
            message="请扫描主手机的无线中继码"
            return@QrCamera
        }
        job = scope.launch {
            try {
                message="正在验证主手机，请保持本页打开"
                PairingService.duringSetup(context) {
                    LanPairing.join(code) { socket ->
                        val bridge = LanBridge()
                        val radio = BlePairingPeripheral(context,"",bridge)
                        try {
                            radio.start()
                            coroutineScope {
                                val monitor = launch {
                                    radio.state.collect {
                                        when (it) {
                                            is BlePairingPeripheral.State.Failed -> {
                                                message="蓝牙中断 · " + it.reason
                                                socket.close()
                                            }
                                            BlePairingPeripheral.State.Advertising -> message="广播中，请在主手机 Muse 添加设备"
                                            BlePairingPeripheral.State.Connected -> message="已连接，等待主手机验证"
                                            else -> Unit
                                        }
                                    }
                                }
                                try {
                                    val saved = bridge.run(socket, radio::notifyPacket)
                                    message = if (saved) "主手机已保存配对" else "主手机未保存，请在主手机核对"
                                    delay(2500)
                                } finally { monitor.cancel() }
                            }
                        } finally { radio.stop() }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                message="配对超时，请重新生成中继码"
            } catch (e: CancellationException) {
                message="已取消"
                throw e
            } catch (_: Exception) {
                if (!message.startsWith("蓝牙中断")) message="中继失败，请检查同一局域网、蓝牙及中继码有效期"
            } finally { job=null }
        }
    }
}
