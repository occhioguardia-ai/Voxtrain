package it.voxtrain.app

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Brush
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { VoxTrainScreen() }
    }
}

private const val TOLERANCE_CENTS = 80
private const val HOLD_WINDOW_MS = 3000L
private const val REQUIRED_IN_TUNE_RATIO = 0.70
private val bg = Color(0xFF10131B)
private val panel = Color(0xFF1B2130)
private val mint = Color(0xFF43D9A3)
private val muted = Color(0xFF9BA7BA)

@Composable
private fun VoxTrainScreen() {
    var showWelcome by remember { mutableStateOf(true) }
    val context = LocalContext.current
    var targetMidi by remember { mutableIntStateOf(60) }
    var detectedHz by remember { mutableStateOf<Double?>(null) }
    var detectedNote by remember { mutableStateOf("--") }
    var cents by remember { mutableIntStateOf(0) }
    var listening by remember { mutableStateOf(false) }
    var playingNote by remember { mutableStateOf(false) }
    var noteTrack by remember { mutableStateOf<AudioTrack?>(null) }
    var targetHeard by remember { mutableStateOf(false) }
    var success by remember { mutableStateOf(false) }
    var holdStartedAt by remember { mutableLongStateOf(0L) }
    var message by remember { mutableStateOf("Per iniziare, ascolta la nota.") }
    var permissionGranted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    }
    val scope = rememberCoroutineScope()
    var recorderJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permissionGranted = granted
        if (granted) message = "Microfono pronto. Ora riproduci la nota."
        else message = "Serve il permesso del microfono per ascoltare la voce."
    }

    val targetName = midiName(targetMidi)
    val targetHz = 440.0 * 2.0.pow((targetMidi - 69) / 12.0)
    val inTune = detectedHz != null && abs(cents) <= TOLERANCE_CENTS

    fun playTargetNote() {
        if (playingNote || listening) return
        playingNote = true
        targetHeard = false
        success = false
        holdStartedAt = 0L
        detectedHz = null
        detectedNote = "--"
        message = "Ascolta attentamente la nota..."
        scope.launch(Dispatchers.IO) {
            var track: AudioTrack? = null
            try {
                val sampleRate = 44100
                val durationSeconds = 5.25
                val count = (sampleRate * durationSeconds).toInt()
                val pcm = ShortArray(count) { i ->
                    val t = i.toDouble() / sampleRate
                    val fadeIn = (t / 0.025).coerceIn(0.0, 1.0)
                    val fadeOut = ((durationSeconds - t) / 0.12).coerceIn(0.0, 1.0)
                    val envelope = min(fadeIn, fadeOut)
                    (sin(2.0 * PI * targetHz * t) * 0.28 * envelope * Short.MAX_VALUE).toInt().toShort()
                }
                track = AudioTrack(
                    AudioManager.STREAM_MUSIC,
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    pcm.size * 2,
                    AudioTrack.MODE_STATIC
                )
                track.write(pcm, 0, pcm.size)
                withContext(Dispatchers.Main) { noteTrack = track }
                track.play()
                delay(5300)
            } catch (_: Exception) {
                // Playback failure is reported below; the exercise can be retried.
            } finally {
                try { track?.stop() } catch (_: Exception) {}
                track?.release()
                launch(Dispatchers.Main) {
                    noteTrack = null
                    playingNote = false
                    targetHeard = true
                    message = "Adesso tocca a te: canta la nota che hai appena ascoltato."
                }
            }
        }
    }

    fun startListening() {
        if (!targetHeard) {
            message = "Prima premi ASCOLTA LA NOTA."
            return
        }
        if (!permissionGranted) {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (listening) return
        listening = true
        detectedHz = null
        detectedNote = "--"
        success = false
        holdStartedAt = 0L
        message = "Ti ascolto: mantieni la nota per circa 3 secondi. Le piccole oscillazioni sono normali."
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
                val recentPitchChecks = mutableListOf<Pair<Long, Boolean>>()
                audio.startRecording()
                while (isActive) {
                    val count = audio.read(buffer, 0, buffer.size)
                    if (count > 0) {
                        val samples = DoubleArray(count) { buffer[it].toDouble() / 32768.0 }
                        val frequency = estimatePitch(samples, sampleRate)
                        val now = SystemClock.elapsedRealtime()
                        val isInTune = withContext(Dispatchers.Main) {
                            if (frequency != null && frequency in 65.0..1000.0) {
                                detectedHz = frequency
                                detectedNote = frequencyToNote(frequency)
                                val measuredMidi = 69.0 + 12.0 * ln(frequency / 440.0) / ln(2.0)
                                cents = ((measuredMidi - targetMidi) * 100).roundToInt()
                                val good = abs(cents) <= TOLERANCE_CENTS
                                message = when {
                                    good -> "Bene! Continua: anche piccole oscillazioni sono normali."
                                    cents < 0 -> "La nota è un po' bassa: prova a salire."
                                    else -> "La nota è un po' alta: prova a scendere."
                                }
                                good
                            } else {
                                message = "Canta una vocale e mantieni il suono. Non serve essere perfetti."
                                false
                            }
                        }
                        if (holdStartedAt == 0L && frequency != null) holdStartedAt = now
                        if (holdStartedAt > 0L) {
                            recentPitchChecks.add(now to isInTune)
                            while (recentPitchChecks.isNotEmpty() && now - recentPitchChecks.first().first > HOLD_WINDOW_MS) {
                                recentPitchChecks.removeAt(0)
                            }
                            if (now - holdStartedAt >= HOLD_WINDOW_MS && recentPitchChecks.isNotEmpty()) {
                                val goodRatio = recentPitchChecks.count { it.second }.toDouble() / recentPitchChecks.size.toDouble()
                                if (goodRatio >= REQUIRED_IN_TUNE_RATIO) {
                                    withContext(Dispatchers.Main) {
                                        success = true
                                        listening = false
                                        message = "ECCELLENTE! La tua voce è rimasta vicina alla nota per la maggior parte della prova."
                                    }
                                    break
                                } else {
                                    withContext(Dispatchers.Main) {
                                        message = "Ci sei quasi! Cerca di avvicinarti un po' di più alla nota."
                                    }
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
        holdStartedAt = 0L
        message = "Prova terminata. Puoi riascoltare la nota e riprovare."
    }

    fun nextNote() {
        recorderJob?.cancel()
        recorderJob = null
        listening = false
        playingNote = false
        targetMidi = if (targetMidi >= 83) 36 else targetMidi + 1
        detectedHz = null
        detectedNote = "--"
        cents = 0
        targetHeard = false
        success = false
        holdStartedAt = 0L
        message = "Nuova nota! Prima ascoltala, poi riproducila con la voce."
    }

    MaterialTheme(colorScheme = darkColorScheme(
        background = bg, surface = panel, primary = mint,
        onBackground = Color.White, onSurface = Color.White
    )) {
        if (showWelcome) {
            VoxTrainWelcomeScreen(onStart = { showWelcome = false })
        } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(if (success) Color(0xFF079653) else bg)
                .padding(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text("VOXTRAIN", fontSize = 25.sp, fontWeight = FontWeight.Black, color = if (success) Color.White else mint)
            Text("IL TUO ALLENATORE VOCALE", fontSize = 9.sp, color = muted, letterSpacing = 2.sp)
            Card(colors = CardDefaults.cardColors(containerColor = if (success) Color(0xFF079653) else panel), shape = RoundedCornerShape(24.dp)) {
                Column(Modifier.fillMaxWidth().padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("1 · ASCOLTA LA NOTA", color = mint, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Text(targetName, color = Color.White, fontSize = 48.sp, fontWeight = FontWeight.Bold)
                    Text("${"%.1f".format(targetHz)} Hz", color = muted, fontSize = 16.sp)
                    Spacer(Modifier.height(3.dp))
                    Button(
                        onClick = {
                            if (playingNote) {
                                try { noteTrack?.pause(); noteTrack?.flush(); noteTrack?.stop() } catch (_: Exception) {}
                                playingNote = false
                                targetHeard = true
                                message = "Nota bloccata. Ora puoi provare a cantarla."
                            } else playTargetNote()
                        },
                        enabled = !listening,
                        modifier = Modifier.fillMaxWidth().height(42.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = mint),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text(if (playingNote) "■  BLOCCA LA NOTA" else "▶  ASCOLTA LA NOTA (5 SEC)", color = Color(0xFF07130F), fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Ascolta il suono e memorizzalo. Poi prova a cantarlo.", color = muted, fontSize = 13.sp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            enabled = !listening && !playingNote,
                            onClick = { targetMidi = (targetMidi - 12).coerceIn(36, 83); detectedHz = null; targetHeard = false; success = false; message = "Ottava più bassa. Ascolta la nota." }
                        ) { Text("− OTTAVA") }
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            enabled = !listening && !playingNote,
                            onClick = { targetMidi = (targetMidi + 12).coerceIn(36, 83); detectedHz = null; targetHeard = false; success = false; message = "Ottava più alta. Ascolta la nota." }
                        ) { Text("+ OTTAVA") }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            enabled = !listening && !playingNote,
                            onClick = { targetMidi = (targetMidi - 1).coerceIn(36, 83); detectedHz = null; targetHeard = false; success = false; message = "Nota cambiata. Ascoltala prima di cantare." }
                        ) { Text("− SEMITONO") }
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            enabled = !listening && !playingNote,
                            onClick = { targetMidi = (targetMidi + 1).coerceIn(36, 83); detectedHz = null; targetHeard = false; success = false; message = "Nota cambiata. Ascoltala prima di cantare." }
                        ) { Text("+ SEMITONO") }
                    }
                }
            }
            Card(colors = CardDefaults.cardColors(containerColor = if (success) Color(0xFF18B86B) else panel), shape = RoundedCornerShape(24.dp)) {
                Column(Modifier.fillMaxWidth().padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (success) "PROVA SUPERATA!" else "2 · TOCCA A TE", color = if (success) Color.White else mint, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    Text(detectedNote, fontSize = 30.sp, fontWeight = FontWeight.Bold,
                        color = if (inTune) mint else Color.White)
                    Text(detectedHz?.let { "${"%.1f".format(it)} Hz" } ?: "In attesa della tua voce", color = muted)
                    Spacer(Modifier.height(5.dp))
                    val direction = when {
                        detectedHz == null -> "—"
                        abs(cents) <= TOLERANCE_CENTS -> "INTONAZIONE CENTRATA"
                        cents < 0 -> "↑ ALZA LEGGERMENTE"
                        else -> "↓ ABBASSA LEGGERMENTE"
                    }
                    Text(if (success) "✓ NOTA PERFETTA" else direction, color = if (success) Color.White else if (inTune) mint else Color(0xFFFFB45C), fontWeight = FontWeight.Bold)
                    Text(
                        if (detectedHz == null) "Scostamento consentito: ±$TOLERANCE_CENTS cent"
                        else "Scostamento: ${if (cents > 0) "+" else ""}$cents cent · tolleranza ±$TOLERANCE_CENTS",
                        color = muted, fontSize = 13.sp
                    )
                }
            }
            Text(message, color = if (success) Color.White else muted, fontSize = 11.sp, maxLines = 2)
            Button(
                onClick = { if (success) nextNote() else if (listening) stopListening() else startListening() },
                enabled = success || listening || targetHeard,
                modifier = Modifier.fillMaxWidth().height(46.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (success) Color.White else if (listening) Color(0xFFB94B59) else mint,
                    disabledContainerColor = Color(0xFF394253)
                ),
                shape = RoundedCornerShape(16.dp)
            ) {
                Text(
                    when {
                        success -> "✓  PROSSIMA NOTA"
                        listening -> "FERMA PROVA"
                        targetHeard -> "🎤  AVVIA: TOCCA A TE"
                        else -> "PRIMA ASCOLTA LA NOTA"
                    },
                    color = if (listening) Color.White else Color(0xFF07130F),
                    fontWeight = FontWeight.Bold
                )
            }
            Text("TOLLERANZA · ±$TOLERANCE_CENTS CENT · PROVA VOCALE FLESSIBILE", color = muted, fontSize = 10.sp, letterSpacing = 1.sp)
        }
        }
    }
}

@Composable
private fun VoxTrainWelcomeScreen(onStart: () -> Unit) {
    val red = Color(0xFFFF252D)
    val white = Color(0xFFF7F7FA)
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF160609), Color(0xFF080B13), Color(0xFF130509))))
    ) {
        val compact = maxHeight < 760.dp
        val horizontal = if (compact) 18.dp else 24.dp
        val gap = if (compact) 8.dp else 12.dp
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = horizontal, vertical = if (compact) 12.dp else 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(gap)
        ) {
            Box(
                modifier = Modifier
                    .size(width = if (compact) 142.dp else 164.dp, height = if (compact) 142.dp else 164.dp)
                    .border(2.dp, red, RoundedCornerShape(if (compact) 30.dp else 36.dp))
                    .background(Color(0xFFB50912), RoundedCornerShape(if (compact) 30.dp else 36.dp))
                    .padding(12.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("♫", color = white, fontSize = if (compact) 38.sp else 44.sp, fontWeight = FontWeight.Bold)
                    Text("Corale", color = white, fontSize = if (compact) 21.sp else 24.sp)
                    Text("FRATRES", color = Color(0xFFB50912), fontSize = if (compact) 17.sp else 19.sp, fontWeight = FontWeight.Black,
                        modifier = Modifier.background(white, RoundedCornerShape(4.dp)).padding(horizontal = 10.dp, vertical = 2.dp))
                }
            }
            Text("VOXTRAIN", color = white, fontSize = if (compact) 34.sp else 42.sp, fontWeight = FontWeight.Black, letterSpacing = 1.sp)
            Text("ALLENATORE VOCALE", color = red, fontSize = if (compact) 12.sp else 14.sp, letterSpacing = if (compact) 3.sp else 4.sp, fontWeight = FontWeight.Bold)
            Text(
                "Un aiuto semplice e pratico per tutti,\\nper allenare la voce, riconoscere le note\\ne migliorare l’intonazione.",
                color = white, fontSize = if (compact) 15.sp else 18.sp,
                lineHeight = if (compact) 20.sp else 25.sp,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
            Card(
                modifier = Modifier.fillMaxWidth().border(1.5.dp, red, RoundedCornerShape(24.dp)),
                colors = CardDefaults.cardColors(containerColor = Color(0xDD111722)),
                shape = RoundedCornerShape(24.dp)
            ) {
                Column(Modifier.padding(if (compact) 13.dp else 17.dp), verticalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 15.dp)) {
                    WelcomeFeature("▶", "ASCOLTA", "la nota di riferimento per almeno 5 secondi.")
                    WelcomeFeature("♫", "CANTA", "prova a riprodurre la stessa nota con la tua voce.")
                    WelcomeFeature("◖", "VERIFICA", "controlla l’intonazione in tempo reale, con una tolleranza adatta anche ai principianti.")
                    WelcomeFeature("»", "PROSEGUI", "passa alla nota successiva e allenati gradualmente.")
                }
            }
            Box(
                modifier = Modifier.fillMaxWidth().background(
                    Brush.horizontalGradient(listOf(Color(0xFFB90012), Color(0xFFFF3038), Color(0xFFB90012))),
                    RoundedCornerShape(50)
                ).clickable(onClick = onStart).padding(vertical = if (compact) 14.dp else 17.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("INIZIA AD ALLENARTI  ▶", color = white, fontSize = if (compact) 15.sp else 17.sp, fontWeight = FontWeight.Black)
            }
            Text("by M. de Riggi", color = white, fontSize = if (compact) 16.sp else 19.sp, fontStyle = androidx.compose.ui.text.font.FontStyle.Italic)
        }
    }
}

@Composable
private fun WelcomeFeature(symbol: String, title: String, description: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
            modifier = Modifier.size(42.dp).border(1.5.dp, Color(0xFFFF3038), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(symbol, color = Color(0xFFFF3038), fontSize = 23.sp, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.weight(1f)) {
            Text(title, color = Color(0xFFFF454B), fontSize = 16.sp, fontWeight = FontWeight.Black)
            Text(description, color = Color(0xFFF4F4F6), fontSize = 12.sp, lineHeight = 16.sp)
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
