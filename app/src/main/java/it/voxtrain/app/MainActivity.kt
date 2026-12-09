package it.voxtrain.app

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { VoxTrainScreen() }
    }
}

private val bg = Color(0xFF10131B)
private val panel = Color(0xFF1B2130)
private val mint = Color(0xFF43D9A3)
private val muted = Color(0xFF9BA7BA)

@Composable
private fun VoxTrainScreen() {
    val context = LocalContext.current
    var targetMidi by remember { mutableIntStateOf(60) }
    var detectedHz by remember { mutableStateOf<Double?>(null) }
    var detectedNote by remember { mutableStateOf("--") }
    var cents by remember { mutableIntStateOf(0) }
    var listening by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("Premi AVVIA e canta la nota") }
    var permissionGranted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    }
    val scope = rememberCoroutineScope()
    var recorderJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permissionGranted = granted
        if (granted) message = "Microfono pronto. Premi AVVIA ALLENAMENTO."
        else message = "Serve il permesso del microfono per ascoltare la voce."
    }

    val targetName = midiName(targetMidi)
    val targetHz = 440.0 * 2.0.pow((targetMidi - 69) / 12.0)
    val inTune = detectedHz != null && abs(cents) <= 35

    fun startListening() {
        if (!permissionGranted) {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (listening) return
        listening = true
        message = "Ti ascolto: mantieni la nota per qualche secondo."
        recorderJob = scope.launch(Dispatchers.IO) {
            val sampleRate = 44100
            val minBuffer = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)
            val audio = AudioRecord(
                MediaRecorder.AudioSource.MIC, sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                minBuffer * 2
            )
            try {
                if (audio.state != AudioRecord.STATE_INITIALIZED) {
                    launch(Dispatchers.Main) {
                        listening = false
                        message = "Microfono non disponibile."
                    }
                    return@launch
                }
                val buffer = ShortArray(4096)
                audio.startRecording()
                while (isActive) {
                    val count = audio.read(buffer, 0, buffer.size)
                    if (count > 0) {
                        val samples = DoubleArray(count) { buffer[it].toDouble() / 32768.0 }
                        val frequency = estimatePitch(samples, sampleRate)
                        launch(Dispatchers.Main) {
                            if (frequency != null && frequency in 65.0..1000.0) {
                                detectedHz = frequency
                                detectedNote = frequencyToNote(frequency)
                                val measuredMidi = 69.0 + 12.0 * ln(frequency / 440.0) / ln(2.0)
                                cents = ((measuredMidi - targetMidi) * 100).roundToInt()
                                message = when {
                                    abs(cents) <= 35 -> "Ottimo! Sei vicino alla nota."
                                    cents < 0 -> "Un po' più in alto."
                                    else -> "Un po' più in basso."
                                }
                            }
                        }
                    }
                }
            } catch (_: SecurityException) {
                launch(Dispatchers.Main) {
                    listening = false
                    message = "Permesso microfono non disponibile."
                }
            } finally {
                try { audio.stop() } catch (_: Exception) {}
                audio.release()
            }
        }
    }

    fun stopListening() {
        listening = false
        recorderJob?.cancel()
        recorderJob = null
        message = "Ascolto fermato."
    }

    MaterialTheme(colorScheme = darkColorScheme(
        background = bg, surface = panel, primary = mint,
        onBackground = Color.White, onSurface = Color.White
    )) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(bg)
                .verticalScroll(rememberScrollState())
                .padding(22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            Text("VOXTRAIN", fontSize = 29.sp, fontWeight = FontWeight.Black, color = mint)
            Text("IL TUO ALLENATORE VOCALE", fontSize = 11.sp, color = muted, letterSpacing = 2.sp)
            Spacer(Modifier.height(8.dp))
            Card(colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(24.dp)) {
                Column(Modifier.fillMaxWidth().padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("NOTA DA CANTARE", color = muted, fontSize = 12.sp)
                    Text(targetName, color = Color.White, fontSize = 64.sp, fontWeight = FontWeight.Bold)
                    Text("${"%.1f".format(targetHz)} Hz", color = muted, fontSize = 16.sp)
                    Spacer(Modifier.height(12.dp))
                    Text("Ascolta la nota nella tua testa e prova a riprodurla con la voce.", color = muted, fontSize = 13.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = { targetMidi = (targetMidi - 1).coerceIn(48, 71); detectedHz = null }) { Text("− SEMITONO") }
                        OutlinedButton(onClick = { targetMidi = (targetMidi + 1).coerceIn(48, 71); detectedHz = null }) { Text("+ SEMITONO") }
                    }
                }
            }
            Card(colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(24.dp)) {
                Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("LA TUA VOCE", color = muted, fontSize = 12.sp)
                    Text(detectedNote, fontSize = 38.sp, fontWeight = FontWeight.Bold,
                        color = if (inTune) mint else Color.White)
                    Text(detectedHz?.let { "${"%.1f".format(it)} Hz" } ?: "In attesa della voce", color = muted)
                    Spacer(Modifier.height(12.dp))
                    val direction = when {
                        detectedHz == null -> "—"
                        abs(cents) <= 35 -> "INTONAZIONE CENTRATA"
                        cents < 0 -> "↑ ALZA LEGGERMENTE"
                        else -> "↓ ABBASSA LEGGERMENTE"
                    }
                    Text(direction, color = if (inTune) mint else Color(0xFFFFB45C), fontWeight = FontWeight.Bold)
                    Text(if (detectedHz == null) "Canta una vocale: A oppure O" else "Scostamento: ${if (cents > 0) "+" else ""}$cents cent", color = muted, fontSize = 13.sp)
                }
            }
            Text(message, color = muted, fontSize = 13.sp)
            Button(
                onClick = { if (listening) stopListening() else startListening() },
                modifier = Modifier.fillMaxWidth().height(54.dp),
                colors = ButtonDefaults.buttonColors(containerColor = if (listening) Color(0xFFB94B59) else mint),
                shape = RoundedCornerShape(16.dp)
            ) {
                Text(if (listening) "FERMA ASCOLTO" else "AVVIA ALLENAMENTO",
                    color = if (listening) Color.White else Color(0xFF07130F),
                    fontWeight = FontWeight.Bold)
            }
            Text("FASE 1 · RICONOSCIMENTO DELLE NOTE", color = muted, fontSize = 10.sp, letterSpacing = 1.sp)
        }
    }
}

private fun midiName(midi: Int): String {
    val names = listOf("DO", "DO♯", "RE", "RE♯", "MI", "FA", "FA♯", "SOL", "SOL♯", "LA", "LA♯", "SI")
    return "${names[midi % 12]}${midi / 12 - 1}"
}

private fun frequencyToNote(hz: Double): String {
    val midi = (69 + 12 * ln(hz / 440.0) / ln(2.0)).roundToInt()
    return midiName(midi)
}

private fun estimatePitch(input: DoubleArray, sampleRate: Int): Double? {
    if (input.size < 1024) return null
    val x = input.copyOf()
    val mean = x.average()
    for (i in x.indices) x[i] -= mean
    val rms = sqrt(x.sumOf { it * it } / x.size)
    if (rms < 0.008) return null

    val minLag = sampleRate / 1000
    val maxLag = min(sampleRate / 65, x.size / 2)
    var bestLag = -1
    var bestCorrelation = 0.0
    for (lag in minLag..maxLag) {
        var corr = 0.0
        var energyA = 0.0
        var energyB = 0.0
        val limit = x.size - lag
        for (i in 0 until limit) {
            corr += x[i] * x[i + lag]
            energyA += x[i] * x[i]
            energyB += x[i + lag] * x[i + lag]
        }
        val normalized = corr / sqrt((energyA * energyB).coerceAtLeast(1e-12))
        if (normalized > bestCorrelation) {
            bestCorrelation = normalized
            bestLag = lag
        }
    }
    if (bestLag <= 0 || bestCorrelation < 0.55) return null
    return sampleRate.toDouble() / bestLag
}
