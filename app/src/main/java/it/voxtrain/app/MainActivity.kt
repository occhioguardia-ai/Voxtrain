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
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.paint
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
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
        setContent { IntoniaScreen() }
    }
}

private const val TOLERANCE_CENTS = 80
private const val HOLD_WINDOW_MS = 3000L
private const val REQUIRED_IN_TUNE_RATIO = 0.70
private val bg = Color(0xFF10131B)
private val panel = Color(0xFF1B2130)
private val mint = Color(0xFFFF3545)
private val muted = Color(0xFF9BA7BA)

@Composable
private fun IntoniaScreen() {
    var showWelcome by remember { mutableStateOf(true) }
    var simpleMode by remember { mutableStateOf(true) }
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
    // La modalità semplice è più permissiva sull’intonazione, ma non confonde le ottave.
    val toleranceCents = if (simpleMode) 100 else 35
    val measuredMidi = targetMidi + cents / 100.0
    val measuredPitchClass = ((measuredMidi.roundToInt() % 12) + 12) % 12
    val sameNoteDifferentOctave = detectedHz != null && measuredPitchClass == targetMidi % 12 && abs(cents) >= 600
    val octaveTooHigh = sameNoteDifferentOctave && cents > 0
    val octaveTooLow = sameNoteDifferentOctave && cents < 0
    val inTune = detectedHz != null && if (simpleMode) {
        detectedNote.replace(Regex("\\d+$"), "") == targetName.replace(Regex("\\d+$"), "")
    } else {
        abs(cents) <= toleranceCents
    }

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
                                val sungPitchClass = frequencyToNote(frequency).replace(Regex("\\d+$"), "")
                                val targetPitchClass = targetName.replace(Regex("\\d+$"), "")
                                val good = if (simpleMode) sungPitchClass == targetPitchClass else abs(cents) <= toleranceCents
                                message = when {
                                    good && simpleMode -> "Bene! Hai cantato la nota giusta."
                                    good -> "Bene! Continua: anche piccole oscillazioni sono normali."
                                    simpleMode -> "Non è ancora la nota giusta. Riprova."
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
            BoxWithConstraints(
                modifier = Modifier.fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            if (simpleMode) listOf(
                                Color(0xFF071B30), Color(0xFF101925), Color(0xFF050A12)
                            ) else listOf(
                                Color(0xFF260B13), Color(0xFF17131B), Color(0xFF05070D)
                            )
                        )
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                val compact = maxHeight < 700.dp
                val modeAccent = if (simpleMode) Color(0xFF238BFF) else Color(0xFFFF3545)
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceEvenly
                ) {
                    if (false) {
                        Column(
                            modifier = Modifier.fillMaxWidth().weight(1f),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.SpaceEvenly
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("INTONIA", fontSize = 26.sp, fontWeight = FontWeight.Black, color = Color.White, letterSpacing = 3.sp)
                                Text("ALLENAMENTO VOCALE · CORALE FRATRES", fontSize = 9.sp, color = Color.White.copy(alpha = .85f), letterSpacing = 1.sp)
                            }
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(containerColor = Color(0xE6091421)),
                                shape = RoundedCornerShape(24.dp),
                                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFFF7B85)),
                                elevation = CardDefaults.cardElevation(defaultElevation = 10.dp)
                            ) {
                                Column(
                                    Modifier.fillMaxWidth().padding(18.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text("LA TUA NOTA", color = mint, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp)
                                    Text(targetName, color = Color.White, fontSize = 54.sp, fontWeight = FontWeight.Black)
                                    Text("Ascolta, poi prova a cantarla", color = Color.White.copy(alpha = .85f), fontSize = 13.sp)
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        when {
                                            success -> "OTTIMO! NOTA RAGGIUNTA"
                                            detectedHz == null && listening -> "TI STO ASCOLTANDO..."
                                            detectedHz == null -> "PRONTO PER INIZIARE"
                                            octaveTooHigh -> "STESSA NOTA, MA TROPPO ALTA DI OTTAVA"
                                            octaveTooLow -> "STESSA NOTA, MA TROPPO BASSA DI OTTAVA"
                                            abs(cents) <= 45 -> "BENE! TONALITÀ CORRETTA"
                                            abs(cents) <= toleranceCents -> "QUASI! ANCORA UN PICCOLO SFORZO"
                                            else -> "DA MIGLIORARE"
                                        },
                                        color = when {
                                            success || (detectedHz != null && abs(cents) <= 45) -> Color(0xFF52F58A)
                                            detectedHz != null && abs(cents) <= toleranceCents -> Color(0xFFFFC45C)
                                            else -> Color(0xFFFF8585)
                                        },
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                    if (detectedHz != null && !success && !sameNoteDifferentOctave && abs(cents) > 45) {
                                        Text(
                                            if (cents < 0) "PROVA A SALIRE LEGGERMENTE" else "PROVA A SCENDERE LEGGERMENTE",
                                            color = Color.White.copy(alpha = .85f),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                    }
                                }
                            }
                            Button(
                                onClick = {
                                    if (playingNote) {
                                        try { noteTrack?.pause(); noteTrack?.flush(); noteTrack?.stop() } catch (_: Exception) {}
                                        playingNote = false
                                        targetHeard = true
                                        message = "Nota bloccata. Ora puoi cantarla."
                                    } else playTargetNote()
                                },
                                enabled = !listening,
                                modifier = Modifier.fillMaxWidth().height(58.dp).shadow(12.dp, RoundedCornerShape(16.dp)),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE71932)),
                                shape = RoundedCornerShape(16.dp),
                                border = androidx.compose.foundation.BorderStroke(1.5.dp, Color(0xFFFFB8BE))
                            ) {
                                Text(if (playingNote) "■  FERMA LA NOTA" else "▶  ASCOLTA LA NOTA", fontSize = 16.sp, color = Color.White, fontWeight = FontWeight.Bold)
                            }
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(containerColor = Color(0xD9091421)),
                                shape = RoundedCornerShape(18.dp),
                                border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = .25f))
                            ) {
                                Column(Modifier.fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(message, color = Color.White, fontSize = 12.sp, maxLines = 2)
                                    Spacer(Modifier.height(8.dp))
                                    Button(
                                        onClick = { if (success) nextNote() else if (listening) stopListening() else startListening() },
                                        enabled = success || listening || targetHeard,
                                        modifier = Modifier.fillMaxWidth().height(54.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = if (success) Color(0xFF159B55) else if (listening) Color(0xFFB94B59) else mint,
                                            disabledContainerColor = Color(0xFF414957)
                                        ),
                                        shape = RoundedCornerShape(14.dp)
                                    ) {
                                        Text(
                                            when {
                                                success -> "PROSSIMA NOTA  »"
                                                listening -> "■  FERMA E RIPROVA"
                                                targetHeard -> "🎤  CANTA ADESSO"
                                                else -> "PRIMA ASCOLTA LA NOTA"
                                            },
                                            color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                    Column(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.SpaceEvenly
                    ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        listOf("SEMPLICE" to true, "PROFESSIONALE" to false).forEach { (label, isSimple) ->
                            val selected = simpleMode == isSimple
                            val accent = if (isSimple) Color(0xFF168CFF) else Color(0xFFFF263D)
                            val buttonShape = RoundedCornerShape(28.dp)
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 4.dp)
                                    .height(36.dp)
                                    .shadow(12.dp, buttonShape)
                                    .background(
                                        Brush.verticalGradient(
                                            if (selected && isSimple) listOf(
                                                Color(0xFFBDEBFF), Color(0xFF168CFF), Color(0xFF0750A4),
                                                Color(0xFF03152E), Color(0xFF020812)
                                            ) else if (selected) listOf(
                                                Color(0xFFFFD6D9), Color(0xFFFF263D), Color(0xFFB50924),
                                                Color(0xFF350611), Color(0xFF100207)
                                            ) else listOf(
                                                Color(0xFFE7EDF5), Color(0xFF65758A), Color(0xFF263449),
                                                Color(0xFF101A29), Color(0xFF070C14)
                                            )
                                        ),
                                        buttonShape
                                    )
                                    .border(2.dp, Brush.verticalGradient(
                                        if (selected && isSimple) listOf(Color.White, Color(0xFF42BFFF), Color(0xFF082D61))
                                        else if (selected) listOf(Color.White, Color(0xFFFF6678), Color(0xFF65091B))
                                        else listOf(Color.White, Color(0xFF8495AA), Color(0xFF111A28))
                                    ), buttonShape)
                                    .border(1.dp, Color.White.copy(alpha = 0.32f), RoundedCornerShape(26.dp))
                                    .clickable(enabled = !listening && !playingNote) {
                                        simpleMode = isSimple
                                        detectedHz = null
                                        detectedNote = "--"
                                        cents = 0
                                        targetHeard = false
                                        success = false
                                        holdStartedAt = 0L
                                        message = if (isSimple) "Modalità semplice: canta la nota senza preoccuparti dell’ottava." else "Modalità professionale: precisione di nota e ottava."
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    Modifier.align(Alignment.TopCenter).fillMaxWidth(0.72f)
                                        .padding(top = 3.dp).height(2.dp)
                                        .background(Color.White.copy(alpha = if (selected) 0.95f else 0.45f), RoundedCornerShape(50))
                                )
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                                    Text(if (isSimple) "♫" else "▥", fontSize = 16.sp, color = Color.White, fontWeight = FontWeight.Bold)
                                    Spacer(Modifier.width(5.dp))
                                    Text(label, fontSize = 9.sp, fontWeight = FontWeight.Black, color = Color.White, letterSpacing = 0.35.sp)
                                }
                            }
                        }
                    }
                    
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("INTONIA", fontSize = if (compact) 22.sp else 26.sp, fontWeight = FontWeight.Black, color = Color.White, letterSpacing = 3.sp)
                        Text("ALLENATORE VOCALE · CORALE FRATRES", fontSize = 9.sp, color = Color.White.copy(alpha = .85f), letterSpacing = 1.4.sp)
                    }

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color(0xE6091421)),
                        shape = RoundedCornerShape(24.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, modeAccent),
                        elevation = CardDefaults.cardElevation(defaultElevation = 10.dp)
                    ) {
                        Column(Modifier.fillMaxWidth().padding(if (compact) 8.dp else 12.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text("ESERCIZIO DI INTONAZIONE", color = modeAccent, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp)
                            Wometer(cents = if (detectedHz == null) 0 else cents, inTune = inTune, compact = compact)
                            Text(if (simpleMode) targetName.replace(Regex("\\d+$"), "") else targetName, color = Color.White, fontSize = if (compact) 34.sp else 42.sp, fontWeight = FontWeight.Black)
                            if (!simpleMode) Text("${"%.1f".format(targetHz)} Hz", color = Color.White.copy(alpha = .88f), fontSize = 13.sp)
                            Text(
                                when {
                                    success -> "✓ INTONAZIONE CENTRATA"
                                    detectedHz == null -> "Ascolta la nota e poi cantala"
                                    inTune -> "✓ NOTA VICINA AL BERSAGLIO"
                                    cents < 0 -> "↑ ALZA LEGGERMENTE LA VOCE"
                                    else -> "↓ ABBASSA LEGGERMENTE LA VOCE"
                                },
                                color = if (success || inTune) Color(0xFF52F58A) else Color.White,
                                fontWeight = FontWeight.Bold, fontSize = 10.sp
                            )
                            if (!simpleMode) Text(detectedHz?.let { "${"%.1f".format(it)} Hz" } ?: "Ascolta la nota di riferimento", color = Color.White.copy(alpha = .78f), fontSize = 10.sp)
                            else Text(if (detectedHz == null) "Ascolta la nota e poi cantala" else if (inTune) "NOTA GIUSTA ✓" else "CERCA LA NOTA CORRETTA", color = Color.White.copy(alpha = .78f), fontSize = 10.sp)
                        }
                    }

                    Button(
                        onClick = {
                            if (playingNote) {
                                try { noteTrack?.pause(); noteTrack?.flush(); noteTrack?.stop() } catch (_: Exception) {}
                                playingNote = false
                                targetHeard = true
                                message = "Nota bloccata. Ora puoi cantarla."
                            } else playTargetNote()
                        },
                        enabled = !listening,
                        modifier = Modifier.fillMaxWidth().height(if (compact) 40.dp else 46.dp).shadow(14.dp, RoundedCornerShape(14.dp)),
                        colors = ButtonDefaults.buttonColors(containerColor = modeAccent),
                        shape = RoundedCornerShape(14.dp),
                        border = androidx.compose.foundation.BorderStroke(1.5.dp, modeAccent.copy(alpha = .65f)),
                        elevation = ButtonDefaults.buttonElevation(defaultElevation = 13.dp, pressedElevation = 2.dp, disabledElevation = 1.dp)
                    ) {
                        Text(if (playingNote) "■  BLOCCA LA NOTA" else "▶  ASCOLTA LA NOTA · 5 SECONDI", color = Color.White, fontWeight = FontWeight.Bold)
                    }

                    @Composable
                    fun TuneKey(label: String, enabled: Boolean, keyModifier: Modifier, action: () -> Unit) {
                        val keyShape = RoundedCornerShape(12.dp)
                        Button(
                            onClick = action, enabled = enabled,
                            modifier = keyModifier.height(if (compact) 46.dp else 52.dp)
                                .shadow(if (enabled) 13.dp else 3.dp, keyShape)
                                .background(
                                    Brush.verticalGradient(
                                        if (simpleMode) listOf(Color(0xFFB9E8FF), Color(0xFF3D9CFF), Color(0xFF123D72), Color(0xFF07172D), Color(0xFF030914))
                                        else listOf(Color(0xFFFFD5D9), Color(0xFFFF5364), Color(0xFF8F1429), Color(0xFF300711), Color(0xFF100207))
                                    ), keyShape
                                )
                                .border(
                                    2.dp,
                                    Brush.verticalGradient(if (simpleMode) listOf(Color.White, Color(0xFF63C6FF), Color(0xFF0B3976)) else listOf(Color.White, Color(0xFFFF7886), Color(0xFF6D0B20))),
                                    keyShape
                                ),
                            contentPadding = PaddingValues(horizontal = 2.dp, vertical = 2.dp),
                            shape = keyShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color.Transparent,
                                contentColor = Color.White,
                                disabledContainerColor = Color.Transparent,
                                disabledContentColor = muted
                            ),
                            elevation = ButtonDefaults.buttonElevation(defaultElevation = 7.dp, pressedElevation = 1.dp, disabledElevation = 0.dp)
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Box(Modifier.align(Alignment.TopCenter).fillMaxWidth(0.68f).padding(top = 2.dp).height(1.5.dp)
                                    .background(Color.White.copy(alpha = 0.72f), RoundedCornerShape(50)))
                                Text(label, fontSize = if (compact) 9.sp else 10.sp, fontWeight = FontWeight.Black, maxLines = 1)
                            }
                        }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        val canChange = !listening && !playingNote
                        TuneKey("− OTTAVA", canChange, Modifier.weight(1f)) { targetMidi = (targetMidi - 12).coerceIn(36, 83); detectedHz = null; targetHeard = false; success = false; message = "Ottava più bassa: ascolta la nota." }
                        TuneKey("+ OTTAVA", canChange, Modifier.weight(1f)) { targetMidi = (targetMidi + 12).coerceIn(36, 83); detectedHz = null; targetHeard = false; success = false; message = "Ottava più alta: ascolta la nota." }
                        TuneKey("− SEMITONO", canChange, Modifier.weight(1f)) { targetMidi = (targetMidi - 1).coerceIn(36, 83); detectedHz = null; targetHeard = false; success = false; message = "Un semitono sotto: ascolta la nota." }
                        TuneKey("+ SEMITONO", canChange, Modifier.weight(1f)) { targetMidi = (targetMidi + 1).coerceIn(36, 83); detectedHz = null; targetHeard = false; success = false; message = "Un semitono sopra: ascolta la nota." }
                    }

                    // Selezione diretta delle sette note naturali, nella stessa ottava.
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        val scaleNotes = listOf("DO", "RE", "MI", "FA", "SOL", "LA", "SI")
                        val scaleMidi = listOf(0, 2, 4, 5, 7, 9, 11)
                        scaleNotes.forEachIndexed { index, label ->
                            TuneKey(label, !listening && !playingNote, Modifier.weight(1f)) {
                                targetMidi = ((targetMidi / 12) * 12 + scaleMidi[index]).coerceIn(36, 83)
                                detectedHz = null
                                detectedNote = "--"
                                cents = 0
                                targetHeard = false
                                success = false
                                holdStartedAt = 0L
                                message = "Hai scelto $label. Ascolta la nota prima di cantarla."
                            }
                        }
                    }

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color(0xD9091421)),
                        shape = RoundedCornerShape(18.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = .25f))
                    ) {
                        Column(Modifier.fillMaxWidth().padding(if (compact) 8.dp else 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(message, color = Color.White, fontSize = 11.sp, maxLines = 2)
                            Spacer(Modifier.height(5.dp))
                            Button(
                                onClick = { if (success) nextNote() else if (listening) stopListening() else startListening() },
                                enabled = success || listening || targetHeard,
                                modifier = Modifier.fillMaxWidth().height(if (compact) 42.dp else 46.dp).shadow(13.dp, RoundedCornerShape(13.dp)),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (success) Color(0xFF159B55) else if (listening) Color(0xFFB94B59) else modeAccent,
                                    disabledContainerColor = Color(0xFF414957)
                                ),
                                shape = RoundedCornerShape(13.dp),
                                border = androidx.compose.foundation.BorderStroke(1.5.dp, Color(0xFFFFA6AE)),
                                elevation = ButtonDefaults.buttonElevation(defaultElevation = 12.dp, pressedElevation = 2.dp, disabledElevation = 1.dp)
                            ) {
                                Text(
                                    when {
                                        success -> "»  PROSSIMA NOTA"
                                        listening -> "■  FERMA PROVA"
                                        targetHeard -> "🎤  CANTA E VERIFICA"
                                        else -> "PRIMA ASCOLTA LA NOTA"
                                    },
                                    color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp
                                )
                            }
                        }
                    }
                    }
                    }
                    Text("by M. de Riggi", color = Color.White.copy(alpha = .8f), fontSize = 10.sp, fontWeight = FontWeight.Light)
                }
            }
        }
    }
}

@Composable
private fun VoxTrainWelcomeScreen(onStart: () -> Unit) {
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize()
            .background(Color(0xFF03050B))
    ) {
        val artwork = painterResource(id = R.drawable.principale)
        // Estende la stessa grafica su tutto il display: il livello di sfondo
        // viene ritagliato e sfocato, mentre l'immagine principale resta integra.
        Image(
            painter = artwork,
            contentDescription = null,
            modifier = Modifier.fillMaxSize().blur(18.dp),
            contentScale = ContentScale.Crop,
            alpha = 0.92f
        )
        Box(Modifier.fillMaxSize().background(Color(0x44000510)))
        Image(
            painter = artwork,
            contentDescription = "INTONIA - Allenatore vocale della Corale FRATRES",
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxSize()
                .padding(vertical = 10.dp),
            contentScale = ContentScale.Fit
        )
        Text("by M. de Riggi", modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 146.dp), color = Color(0xFFFFE3A3), fontSize = 14.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp)
        Image(
            painter = painterResource(id = R.drawable.fratres_logo_small),
            contentDescription = "Corale FRATRES",
            modifier = Modifier.align(Alignment.TopEnd).padding(top = 22.dp, end = 22.dp).size(58.dp),
            contentScale = ContentScale.Fit
        )
        Button(onClick = onStart, modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 24.dp, vertical = 76.dp).height(54.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE71932)),
            shape = RoundedCornerShape(15.dp),
            border = androidx.compose.foundation.BorderStroke(1.5.dp, Color(0xFFFFB8BE))) {
            Text("▶  VAI AL GIOCO", color = Color.White, fontWeight = FontWeight.Black, fontSize = 16.sp)
        }
    }
}

@Composable
private fun Wometer(cents: Int, inTune: Boolean, compact: Boolean) {
    Canvas(modifier = Modifier.fillMaxWidth().height(if (compact) 112.dp else 132.dp)) {
        val cx = size.width / 2f
        val radius = min(size.width * 0.39f, size.height * 0.88f)
        val cy = size.height * 0.94f
        val rect = androidx.compose.ui.geometry.Rect(cx - radius, cy - radius, cx + radius, cy + radius)
        val thick = if (compact) 13.dp.toPx() else 16.dp.toPx()
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(Color(0xFF26384B), Color(0xFF07111D), Color(0xFF02060D)),
                center = Offset(cx, cy), radius = radius * 1.35f
            ),
            radius = radius * 1.10f, center = Offset(cx, cy + radius * .12f)
        )
        drawArc(Color.Black, 180f, 180f, false, rect.topLeft, rect.size,
            style = Stroke(thick + 7.dp.toPx(), cap = StrokeCap.Round))
        drawArc(Color(0xFF9BAFC3), 180f, 180f, false, rect.topLeft, rect.size,
            style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
        val segments = listOf(
            Triple(180f, 42f, Color(0xFFE62D3B)),
            Triple(222f, 28f, Color(0xFFFF9E27)),
            Triple(250f, 40f, if (inTune) Color(0xFF32F36B) else Color(0xFFFFB52E)),
            Triple(290f, 28f, Color(0xFFFF9E27)),
            Triple(318f, 42f, Color(0xFFE62D3B))
        )
        segments.forEach { (start, sweep, color) ->
            drawArc(Color.Black, start, sweep, false, rect.topLeft, rect.size,
                style = Stroke(thick + 3.dp.toPx(), cap = StrokeCap.Round))
            drawArc(color, start, sweep, false, rect.topLeft, rect.size,
                style = Stroke(thick, cap = StrokeCap.Round))
            drawArc(Color.White.copy(alpha = .30f), start, sweep, false, rect.topLeft, rect.size,
                style = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round))
        }
        for (i in 0..10) {
            val angle = Math.toRadians(180.0 + i * 18.0)
            val r1 = radius - thick * .9f
            val r2 = radius - thick * 1.55f
            drawLine(
                Color.White.copy(alpha = if (i == 5) .95f else .58f),
                Offset(cx + cos(angle).toFloat() * r1, cy + sin(angle).toFloat() * r1),
                Offset(cx + cos(angle).toFloat() * r2, cy + sin(angle).toFloat() * r2),
                strokeWidth = if (i == 5) 2.5.dp.toPx() else 1.2.dp.toPx(),
                cap = StrokeCap.Round
            )
        }
        val angle = Math.toRadians(180.0 + ((cents.coerceIn(-50, 50) + 50) / 100.0) * 180.0)
        val tip = Offset(cx + cos(angle).toFloat() * radius * .78f, cy + sin(angle).toFloat() * radius * .78f)
        drawLine(Color.Black.copy(alpha = .85f), Offset(cx + 2.dp.toPx(), cy + 3.dp.toPx()),
            tip + Offset(2.dp.toPx(), 3.dp.toPx()), 6.dp.toPx(), StrokeCap.Round)
        drawLine(Color.White, Offset(cx, cy), tip, 3.5.dp.toPx(), StrokeCap.Round)
        drawCircle(Color(0xFFFF3545), 9.dp.toPx(), Offset(cx, cy))
        drawCircle(Color(0xFFFFD8DC), 4.dp.toPx(), Offset(cx, cy))
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("BASSO", color = Color(0xFFFF737B), fontSize = 11.sp, fontWeight = FontWeight.Black, letterSpacing = 1.sp)
        Text(if (inTune) "NOTA GIUSTA ✓" else "INTONAZIONE", color = if (inTune) Color(0xFF32F36B) else Color(0xFFB7C7D9), fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        Text("ALTO", color = Color(0xFFFFB52E), fontSize = 11.sp, fontWeight = FontWeight.Black, letterSpacing = 1.sp)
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
    // Rilevamento fondamentale con YIN: riduce gli errori di ottava causati
    // dalle armoniche della voce e gestisce meglio timbri e vibrato.
    if (input.size < 2048) return null
    val x = input.copyOf()
    val mean = x.average()
    for (i in x.indices) x[i] -= mean
    val rms = sqrt(x.sumOf { it * it } / x.size)
    if (rms < 0.008) return null

    val minLag = max(2, sampleRate / 1000)
    val maxLag = min(sampleRate / 65, x.size / 2)
    if (maxLag <= minLag + 2) return null

    val difference = DoubleArray(maxLag + 1)
    for (lag in 1..maxLag) {
        var sum = 0.0
        val limit = x.size - lag
        for (i in 0 until limit) {
            val delta = x[i] - x[i + lag]
            sum += delta * delta
        }
        difference[lag] = sum
    }

    // Cumulative Mean Normalized Difference Function (CMNDF).
    val cmndf = DoubleArray(maxLag + 1)
    cmndf[0] = 1.0
    var runningSum = 0.0
    for (lag in 1..maxLag) {
        runningSum += difference[lag]
        cmndf[lag] = if (runningSum > 1e-12) difference[lag] * lag / runningSum else 1.0
    }

    // Prefer the first convincing valley, rather than a later harmonic valley:
    // this helps preserve the sung octave (e.g. DO4, not DO3 or DO5).
    val threshold = 0.16
    var chosenLag = -1
    var lag = minLag
    while (lag < maxLag) {
        if (cmndf[lag] < threshold) {
            while (lag + 1 <= maxLag && cmndf[lag + 1] < cmndf[lag]) lag++
            chosenLag = lag
            break
        }
        lag++
    }
    if (chosenLag < 0) {
        var best = Double.POSITIVE_INFINITY
        for (candidate in minLag..maxLag) {
            if (cmndf[candidate] < best) {
                best = cmndf[candidate]
                chosenLag = candidate
            }
        }
        if (chosenLag < 0 || best > 0.30) return null
    }

    // Sub-sample parabolic interpolation improves pitch precision.
    val refinedLag = if (chosenLag > minLag && chosenLag < maxLag) {
        val left = cmndf[chosenLag - 1]
        val center = cmndf[chosenLag]
        val right = cmndf[chosenLag + 1]
        val denominator = left - 2.0 * center + right
        if (kotlin.math.abs(denominator) > 1e-12) {
            chosenLag + 0.5 * (left - right) / denominator
        } else chosenLag.toDouble()
    } else chosenLag.toDouble()

    if (refinedLag <= 0.0) return null
    val frequency = sampleRate.toDouble() / refinedLag
    return frequency.takeIf { it in 65.0..1000.0 }
}
