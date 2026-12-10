package it.voxtrain.app

import android.Manifest
import android.content.Context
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
private val muted = Color(0xFF9BA7BA)

@Composable
private fun IntoniaScreen() {
    var showWelcome by remember { mutableStateOf(true) }
    var simpleMode by remember { mutableStateOf(progressPrefs.getBoolean("simple_mode", true)) }
    val context = LocalContext.current
    val progressPrefs = remember { context.getSharedPreferences("intonia_progress", Context.MODE_PRIVATE) }
    var targetMidi by remember { mutableIntStateOf(progressPrefs.getInt("target_midi", 60).coerceIn(36, 83)) }
    var simpleCompleted by remember { mutableIntStateOf(progressPrefs.getInt("simple_completed", 0)) }
    var professionalCompleted by remember { mutableIntStateOf(progressPrefs.getInt("professional_completed", 0)) }
    var simpleAttempts by remember { mutableIntStateOf(progressPrefs.getInt("simple_attempts", 0)) }
    var professionalAttempts by remember { mutableIntStateOf(progressPrefs.getInt("professional_attempts", 0)) }
    var smoothedCents by remember { mutableFloatStateOf(0f) }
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
    val accent = if (simpleMode) Color(0xFF55C8FF) else Color(0xFFFF3545)
    val accentStrong = if (simpleMode) Color(0xFF087FB8) else Color(0xFFE71932)
    val accentSoft = if (simpleMode) Color(0xFFB7E9FF) else Color(0xFFFFB7BE)
    val activeToleranceCents = if (simpleMode) 100 else TOLERANCE_CENTS
    val currentCompleted = if (simpleMode) simpleCompleted else professionalCompleted
    val currentAttempts = if (simpleMode) simpleAttempts else professionalAttempts
    val inTune = detectedHz != null && abs(cents) <= activeToleranceCents

    fun playTargetNote() {
        if (playingNote || listening) return
        playingNote = true
        targetHeard = false
        success = false
        holdStartedAt = 0L
        detectedHz = null
        detectedNote = "--"
        smoothedCents = 0f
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
        if (simpleMode) {
            simpleAttempts++
            progressPrefs.edit().putInt("simple_attempts", simpleAttempts).apply()
        } else {
            professionalAttempts++
            progressPrefs.edit().putInt("professional_attempts", professionalAttempts).apply()
        }
        listening = true
        detectedHz = null
        detectedNote = "--"
        smoothedCents = 0f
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
                                val rawCents = ((measuredMidi - targetMidi) * 100).coerceIn(-100.0, 100.0).toFloat()
                                smoothedCents = if (smoothedCents == 0f) rawCents else smoothedCents + (rawCents - smoothedCents) * 0.22f
                                cents = smoothedCents.roundToInt()
                                val good = abs(cents) <= activeToleranceCents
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
                                        if (!success) {
                                            if (simpleMode) {
                                                simpleCompleted++
                                                progressPrefs.edit().putInt("simple_completed", simpleCompleted).apply()
                                            } else {
                                                professionalCompleted++
                                                progressPrefs.edit().putInt("professional_completed", professionalCompleted).apply()
                                            }
                                        }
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
        progressPrefs.edit().putInt("target_midi", targetMidi).apply()
        detectedHz = null
        detectedNote = "--"
        cents = 0
        targetHeard = false
        success = false
        holdStartedAt = 0L
        message = "Nuova nota! Prima ascoltala, poi riproducila con la voce."
    }

    MaterialTheme(colorScheme = darkColorScheme(
        background = bg, surface = panel, primary = accent,
        onBackground = Color.White, onSurface = Color.White
    )) {
        if (showWelcome) {
            VoxTrainWelcomeScreen(onStart = { showWelcome = false })
        } else {
            BoxWithConstraints(
                modifier = Modifier.fillMaxSize()
                    .paint(painterResource(id = R.drawable.file_00000000321081f4915c32e8edeef53b), contentScale = ContentScale.Crop)
                    .background(if (simpleMode) Color(0xB8123A55) else Color(0xB82B080D))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                val compact = maxHeight < 700.dp
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceEvenly
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.SpaceEvenly
                    ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("INTONIA", fontSize = if (compact) 22.sp else 26.sp, fontWeight = FontWeight.Black, color = Color.White, letterSpacing = 3.sp)
                        Text("ALLENATORE VOCALE · CORALE FRATRES", fontSize = 9.sp, color = Color.White.copy(alpha = .85f), letterSpacing = 1.4.sp)
                    }

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color(0xE6091421)),
                        shape = RoundedCornerShape(24.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, accent),
                        elevation = CardDefaults.cardElevation(defaultElevation = 10.dp)
                    ) {
                        Column(Modifier.fillMaxWidth().padding(if (compact) 8.dp else 12.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text("ESERCIZIO DI INTONAZIONE", color = accent, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp)
                            Wometer(cents = if (detectedHz == null) 0 else cents, inTune = inTune, compact = compact, accent = accent, accentSoft = accentSoft)
                            Text("PROGRESSI  ·  $currentCompleted note riuscite / $currentAttempts prove", color = accentSoft, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                            Text(targetName, color = Color.White, fontSize = if (compact) 34.sp else 42.sp, fontWeight = FontWeight.Black)
                            Text("${"%.1f".format(targetHz)} Hz", color = Color.White.copy(alpha = .88f), fontSize = 13.sp)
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
                            Text(detectedHz?.let { "${"%.1f".format(it)} Hz" } ?: "Ascolta la nota di riferimento", color = Color.White.copy(alpha = .78f), fontSize = 10.sp)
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
                        colors = ButtonDefaults.buttonColors(containerColor = accentStrong),
                        shape = RoundedCornerShape(14.dp),
                        border = androidx.compose.foundation.BorderStroke(1.5.dp, accentSoft),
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
                                        listOf(Color(0xFF71829B), Color(0xFF39475C), Color(0xFF172131), Color(0xFF0B111B))
                                    ), keyShape
                                )
                                .border(
                                    1.8.dp,
                                    Brush.verticalGradient(listOf(accentSoft, accent, accentStrong)),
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
                                Text(label, fontSize = if (compact) 9.sp else 10.sp, fontWeight = FontWeight.Black, maxLines = 1)
                            }
                        }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        val canChange = !listening && !playingNote
                        TuneKey("− OTTAVA", canChange, Modifier.weight(1f)) { targetMidi = (targetMidi - 12).coerceIn(36, 83); progressPrefs.edit().putInt("target_midi", targetMidi).apply(); detectedHz = null; smoothedCents = 0f; targetHeard = false; success = false; message = "Ottava più bassa: ascolta la nota." }
                        TuneKey("+ OTTAVA", canChange, Modifier.weight(1f)) { targetMidi = (targetMidi + 12).coerceIn(36, 83); progressPrefs.edit().putInt("target_midi", targetMidi).apply(); detectedHz = null; smoothedCents = 0f; targetHeard = false; success = false; message = "Ottava più alta: ascolta la nota." }
                        TuneKey("− SEMITONO", canChange, Modifier.weight(1f)) { targetMidi = (targetMidi - 1).coerceIn(36, 83); progressPrefs.edit().putInt("target_midi", targetMidi).apply(); detectedHz = null; smoothedCents = 0f; targetHeard = false; success = false; message = "Un semitono sotto: ascolta la nota." }
                        TuneKey("+ SEMITONO", canChange, Modifier.weight(1f)) { targetMidi = (targetMidi + 1).coerceIn(36, 83); progressPrefs.edit().putInt("target_midi", targetMidi).apply(); detectedHz = null; smoothedCents = 0f; targetHeard = false; success = false; message = "Un semitono sopra: ascolta la nota." }
                    }

                    // Selezione diretta delle sette note naturali, nella stessa ottava.
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        val scaleNotes = listOf("DO", "RE", "MI", "FA", "SOL", "LA", "SI")
                        val scaleMidi = listOf(0, 2, 4, 5, 7, 9, 11)
                        scaleNotes.forEachIndexed { index, label ->
                            TuneKey(label, !listening && !playingNote, Modifier.weight(1f)) {
                                targetMidi = ((targetMidi / 12) * 12 + scaleMidi[index]).coerceIn(36, 83)
                                progressPrefs.edit().putInt("target_midi", targetMidi).apply()
                                smoothedCents = 0f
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
                                    containerColor = if (success) Color(0xFF159B55) else if (listening) Color(0xFFB94B59) else accentStrong,
                                    disabledContainerColor = Color(0xFF414957)
                                ),
                                shape = RoundedCornerShape(13.dp),
                                border = androidx.compose.foundation.BorderStroke(1.5.dp, accentSoft),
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
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("MODALITÀ", color = Color.White.copy(alpha = .78f), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.width(10.dp))
                        OutlinedButton(
                            onClick = { if (!listening && !playingNote) { simpleMode = !simpleMode; progressPrefs.edit().putBoolean("simple_mode", simpleMode).apply() } },
                            enabled = !listening && !playingNote,
                            modifier = Modifier.heightIn(min = 44.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            border = androidx.compose.foundation.BorderStroke(1.5.dp, accent),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)
                        ) {
                            Text(if (simpleMode) "SEMPLICE  ·  passa a PROFESSIONALE" else "PROFESSIONALE  ·  passa a SEMPLICE", fontSize = 10.sp, fontWeight = FontWeight.Bold)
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
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFF030916), Color(0xFF080B18), Color(0xFF02040A))
                )
            )
            .padding(horizontal = 22.dp, vertical = 18.dp)
    ) {
        val compact = maxHeight < 700.dp
        val blue = Color(0xFF21C8FF)
        val red = Color(0xFFFF3545)
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceEvenly
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    "♫  INTONIA",
                    color = Color.White,
                    fontSize = if (compact) 34.sp else 42.sp,
                    fontWeight = FontWeight.Black
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "GIOCO DI RICONOSCIMENTO DELLE NOTE",
                    color = Color(0xFFDCEBFA),
                    fontSize = if (compact) 10.sp else 12.sp,
                    letterSpacing = 2.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("🎙", fontSize = if (compact) 76.sp else 96.sp)
                Text(
                    "Scegli la tua modalità",
                    color = Color.White,
                    fontSize = if (compact) 19.sp else 22.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(
                    modifier = Modifier.weight(1f)
                        .border(2.dp, blue, RoundedCornerShape(22.dp))
                        .background(Color(0xFF061C32), RoundedCornerShape(22.dp))
                        .padding(horizontal = 10.dp, vertical = if (compact) 14.dp else 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("♫", color = blue, fontSize = if (compact) 34.sp else 42.sp)
                    Text("SEMPLICE", color = Color.White, fontSize = if (compact) 16.sp else 19.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Riconoscimento delle note più accessibile, ideale per allenarsi e divertirsi.",
                        color = Color(0xFFEAF6FF),
                        fontSize = if (compact) 11.sp else 13.sp,
                        lineHeight = if (compact) 15.sp else 18.sp
                    )
                }
                Column(
                    modifier = Modifier.weight(1f)
                        .border(2.dp, red, RoundedCornerShape(22.dp))
                        .background(Color(0xFF300B15), RoundedCornerShape(22.dp))
                        .padding(horizontal = 10.dp, vertical = if (compact) 14.dp else 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("▥", color = red, fontSize = if (compact) 34.sp else 42.sp)
                    Text("PROFESSIONALE", color = Color.White, fontSize = if (compact) 14.sp else 17.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Maggiore precisione e tolleranza più rigorosa, per un allenamento avanzato.",
                        color = Color(0xFFFFEDF0),
                        fontSize = if (compact) 11.sp else 13.sp,
                        lineHeight = if (compact) 15.sp else 18.sp
                    )
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Button(
                    onClick = onStart,
                    modifier = Modifier.fillMaxWidth(0.82f).height(if (compact) 52.dp else 58.dp),
                    shape = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF168FD0),
                        contentColor = Color.White
                    ),
                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 7.dp)
                ) {
                    Text(
                        "ENTRA NEL GIOCO  ▶",
                        fontSize = if (compact) 15.sp else 17.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 1.sp
                    )
                }
                Spacer(Modifier.height(9.dp))
                Text(
                    "La modalità si può cambiare anche durante l'uso",
                    color = Color(0xFF9FB5CC),
                    fontSize = 10.sp
                )
                Text("♫  ━━━━━━━━━━━━━━━━━  ♫", color = Color(0xFF8DCFFF), fontSize = 16.sp)
            }
        }
    }
}

@Composable
private fun Wometer(cents: Int, inTune: Boolean, compact: Boolean, accent: Color, accentSoft: Color) {
    val animatedCents by androidx.compose.animation.core.animateFloatAsState(
        targetValue = cents.toFloat(),
        animationSpec = androidx.compose.animation.core.tween(durationMillis = 110, easing = androidx.compose.animation.core.FastOutSlowInEasing),
        label = "intonation-needle"
    )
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
            Triple(180f, 42f, accent),
            Triple(222f, 28f, Color(0xFFFF9E27)),
            Triple(250f, 40f, if (inTune) Color(0xFF32F36B) else Color(0xFFFFB52E)),
            Triple(290f, 28f, Color(0xFFFF9E27)),
            Triple(318f, 42f, accent)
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
        val angle = Math.toRadians(180.0 + ((animatedCents.coerceIn(-50f, 50f) + 50f) / 100f * 180f).toDouble())
        val tip = Offset(cx + cos(angle).toFloat() * radius * .78f, cy + sin(angle).toFloat() * radius * .78f)
        drawLine(Color.Black.copy(alpha = .85f), Offset(cx + 2.dp.toPx(), cy + 3.dp.toPx()),
            tip + Offset(2.dp.toPx(), 3.dp.toPx()), 6.dp.toPx(), StrokeCap.Round)
        drawLine(Color.White, Offset(cx, cy), tip, 3.5.dp.toPx(), StrokeCap.Round)
        drawCircle(accent, 9.dp.toPx(), Offset(cx, cy))
        drawCircle(accentSoft, 4.dp.toPx(), Offset(cx, cy))
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("BASSO", color = accent, fontSize = 11.sp, fontWeight = FontWeight.Black, letterSpacing = 1.sp)
        Text(if (inTune) "NOTA GIUSTA ✓" else "INTONAZIONE", color = if (inTune) Color(0xFF32F36B) else Color(0xFFB7C7D9), fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        Text("ALTO", color = accent, fontSize = 11.sp, fontWeight = FontWeight.Black, letterSpacing = 1.sp)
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
