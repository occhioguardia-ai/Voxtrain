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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.*

class MainActivity : ComponentActivity() {
    private fun hideNavigationBar() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.navigationBars())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hideNavigationBar()
        setContent { IntoniaScreen() }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideNavigationBar()
    }
}

private const val TOLERANCE_CENTS = 80
private const val HOLD_WINDOW_MS = 5000L
private const val GAME_NOTE_WINDOW_MS = 7000L
private const val REQUIRED_IN_TUNE_RATIO = 0.70
private val bg = Color(0xFF10131B)
private val panel = Color(0xFF1B2130)
private val mint = Color(0xFFFF3545)
private val muted = Color(0xFF9BA7BA)

@Composable
private fun IntoniaScreen() {
    val context = LocalContext.current
    val progressPrefs = remember { context.getSharedPreferences("intonia_progress", Context.MODE_PRIVATE) }
    var showWelcome by remember { mutableStateOf(true) }
    var showChallenge by remember { mutableStateOf(false) }
    var simpleMode by remember { mutableStateOf(progressPrefs.getBoolean("simple_mode", true)) }
    var challengeWifi by remember { mutableStateOf(false) }
    var targetMidi by remember { mutableIntStateOf(progressPrefs.getInt("target_midi", 60).coerceIn(36, 83)) }
    var simpleCompleted by remember { mutableIntStateOf(progressPrefs.getInt("simple_completed", 0)) }
    var professionalCompleted by remember { mutableIntStateOf(progressPrefs.getInt("professional_completed", 0)) }
    var simpleAttempts by remember { mutableIntStateOf(progressPrefs.getInt("simple_attempts", 0)) }
    var professionalAttempts by remember { mutableIntStateOf(progressPrefs.getInt("professional_attempts", 0)) }
    var detectedHz by remember { mutableStateOf<Double?>(null) }
    var detectedNote by remember { mutableStateOf("--") }
    var cents by remember { mutableIntStateOf(0) }
    var smoothedCents by remember { mutableFloatStateOf(0f) }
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
    val currentCompleted = if (simpleMode) simpleCompleted else professionalCompleted
    val currentAttempts = if (simpleMode) simpleAttempts else professionalAttempts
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
        cents = 0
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
        cents = 0
        smoothedCents = 0f
        success = false
        holdStartedAt = 0L
        message = "Hai fino a 7 secondi per trovare la nota. Segui il tuner e avvicinati al centro."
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
                    if (count < 0) {
                        withContext(Dispatchers.Main) {
                            listening = false
                            message = "Lettura del microfono interrotta. Premi ASCOLTA LA NOTA e riprova."
                        }
                        break
                    }
                    if (count == 0) {
                        delay(10)
                        continue
                    }
                    if (count > 0) {
                        val samples = DoubleArray(count / 2) { buffer[it * 2].toDouble() / 32768.0 }
                        val frequency = estimatePitch(samples, sampleRate / 2)
                        val now = SystemClock.elapsedRealtime()
                        val isInTune = withContext(Dispatchers.Main) {
                            if (frequency != null && frequency in 65.0..1000.0) {
                                val firstPitchSample = detectedHz == null
                                detectedHz = frequency
                                detectedNote = frequencyToNote(frequency)
                                val measuredMidi = 69.0 + 12.0 * ln(frequency / 440.0) / ln(2.0)
                                val rawCents = ((measuredMidi - targetMidi) * 100).coerceIn(-1200.0, 1200.0).toFloat()
                                smoothedCents = if (firstPitchSample) rawCents else smoothedCents + (rawCents - smoothedCents) * 0.28f
                                cents = smoothedCents.roundToInt()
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
        smoothedCents = 0f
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
            VoxTrainWelcomeScreen(
                onSimple = { simpleMode = true; progressPrefs.edit().putBoolean("simple_mode", true).apply(); showWelcome = false },
                onProfessional = { simpleMode = false; progressPrefs.edit().putBoolean("simple_mode", false).apply(); showWelcome = false },
                onChallenge = { challengeWifi = false; showWelcome = false; showChallenge = true },
                onWifi = { challengeWifi = true; showWelcome = false; showChallenge = true }
            )
        } else if (showChallenge) {
            IntoniaChallengeScreen(onBack = { showChallenge = false }, simpleMode = simpleMode, startWifi = challengeWifi)
        } else {
            BoxWithConstraints(
                modifier = Modifier.fillMaxSize()
                    .background(Brush.verticalGradient(listOf(Color(0xFF050D1B), Color(0xFF080D19), if(simpleMode) Color(0xFF102947) else Color(0xFF35101A))))
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 2.dp).navigationBarsPadding()
            ) {
                        // Skin grafico originale caricato dalla repository; i controlli restano nativi e interattivi.
                        Image(
                            painter = painterResource(if (simpleMode) R.drawable.base else R.drawable.professionale),
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                            alpha = 0.24f
                        )
                        val compact = maxHeight < 900.dp
                val modeAccent = if (simpleMode) Color(0xFF238BFF) else Color(0xFFFF3545)
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp)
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
                                colors = CardDefaults.cardColors(containerColor = Color(0xFF0A1422)),
                                shape = RoundedCornerShape(24.dp),
                                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFFF7B85)),
                                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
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
                                modifier = Modifier.fillMaxWidth().height(58.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE71932)),
                                shape = RoundedCornerShape(16.dp),
                                border = androidx.compose.foundation.BorderStroke(1.5.dp, Color(0xFFFFB8BE))
                            ) {
                                Text(if (playingNote) "■  FERMA LA NOTA" else "▶  ASCOLTA LA NOTA", fontSize = 16.sp, color = Color.White, fontWeight = FontWeight.Bold)
                            }
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(containerColor = Color(0xFF0A1422)),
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
                                    .height(if (compact) 40.dp else 46.dp)
                                    .background(
                                        Brush.verticalGradient(
                                            if (selected) listOf(
                                                accent.copy(alpha = 0.98f),
                                                accent.copy(alpha = 0.78f),
                                                Color(0xFF15243B),
                                                Color(0xFF050A14)
                                            ) else listOf(
                                                Color(0xFF68778C),
                                                Color(0xFF263449),
                                                Color(0xFF0A111D)
                                            )
                                        ),
                                        buttonShape
                                    )
                                    .border(2.dp, if (selected) accent else Color(0xFF9BA7BA).copy(alpha = 0.85f), buttonShape)
                                    .clickable(enabled = !listening && !playingNote) {
                                        simpleMode = isSimple
                                        progressPrefs.edit().putBoolean("simple_mode", simpleMode).apply()
                                        detectedHz = null
                                        smoothedCents = 0f
                                        detectedNote = "--"
                                        cents = 0
                                        targetHeard = false
                                        success = false
                                        holdStartedAt = 0L
                                        message = if (isSimple) "Modalità semplice: canta la nota senza preoccuparti dell’ottava." else "Modalità professionale: precisione di nota e ottava."
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                                    Text(if (isSimple) "♫" else "▥", fontSize = 17.sp, color = Color.White, fontWeight = FontWeight.Bold)
                                    Spacer(Modifier.width(7.dp))
                                    Text(label, fontSize = if (compact) 10.sp else 12.sp, fontWeight = FontWeight.ExtraBold, color = Color.White, maxLines = 1)
                                }
                            }
                        }
                    }
                    
                    Button(onClick = { if (!listening && !playingNote) showChallenge = true },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp).height(if (compact) 40.dp else 44.dp)
                            ,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF102A4C)),
                        shape = RoundedCornerShape(15.dp),
                        border = androidx.compose.foundation.BorderStroke(1.8.dp, Color(0xFF6FB7FF)),
                        elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp)) {
                        Text("🏆  GIOCA LA SFIDA  ·  1–4 GIOCATORI", fontSize = if (compact) 10.sp else 13.sp,
                            fontWeight = FontWeight.Black, color = Color.White, maxLines = 1)
                    }

                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("INTONIA", fontSize = if (compact) 19.sp else 24.sp, fontWeight = FontWeight.Black, color = Color.White, letterSpacing = 3.sp)
                        Text("ALLENATORE VOCALE · CORALE FRATRES", fontSize = 9.sp, color = Color.White.copy(alpha = .85f), letterSpacing = 1.4.sp)
                    }

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF0A1422)),
                        shape = RoundedCornerShape(20.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, modeAccent),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                    ) {
                        Column(Modifier.fillMaxWidth().padding(if (compact) 7.dp else 10.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("ESERCIZIO DI INTONAZIONE", color = modeAccent, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp)
                            Wometer(cents = if (detectedHz == null) 0 else cents, inTune = inTune, compact = true)
                            Text("PROGRESSI  ·  $currentCompleted riuscite / $currentAttempts prove", color = Color.White.copy(alpha = .82f), fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                            Text(if (simpleMode) targetName.replace(Regex("\\d+$"), "") else targetName, color = Color.White, fontSize = if (compact) 25.sp else 34.sp, fontWeight = FontWeight.Black)
                            if (!simpleMode) Text("${"%.1f".format(targetHz)} Hz", color = Color.White.copy(alpha = .88f), fontSize = 11.sp)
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
                        modifier = Modifier.fillMaxWidth().height(if (compact) 48.dp else 54.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = modeAccent),
                        shape = RoundedCornerShape(14.dp),
                        border = androidx.compose.foundation.BorderStroke(1.5.dp, modeAccent.copy(alpha = .65f)),
                        elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp, disabledElevation = 0.dp)
                    ) {
                        Text(if (playingNote) "■  BLOCCA LA NOTA" else "▶  ASCOLTA LA NOTA · 5 SECONDI", color = Color.White, fontWeight = FontWeight.Bold, fontSize = if (compact) 13.sp else 15.sp, maxLines = 1)
                    }

                    @Composable
                    fun TuneKey(label: String, enabled: Boolean, keyModifier: Modifier, action: () -> Unit) {
                        val keyShape = RoundedCornerShape(12.dp)
                        Button(
                            onClick = action, enabled = enabled,
                            modifier = keyModifier.height(if (compact) 52.dp else 58.dp)
                                .background(
                                    Brush.verticalGradient(
                                        listOf(Color(0xFF71829B), Color(0xFF39475C), Color(0xFF172131), Color(0xFF0B111B))
                                    ), keyShape
                                )
                                .border(
                                    1.8.dp,
                                    Brush.verticalGradient(if (simpleMode) listOf(Color(0xFFD8EAFF), Color(0xFF3D9CFF), Color(0xFF124A91)) else listOf(Color(0xFFFFD5D9), Color(0xFFFF5364), Color(0xFF9B1C32))),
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
                            elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp, disabledElevation = 0.dp)
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(label, fontSize = if (compact) 9.sp else 11.sp, lineHeight = if (compact) 10.sp else 12.sp, fontWeight = FontWeight.Black, maxLines = 2, textAlign = TextAlign.Center)
                            }
                        }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        val canChange = !listening && !playingNote
                        TuneKey("−\\nOTTAVA", canChange, Modifier.weight(1f)) { targetMidi = (targetMidi - 12).coerceIn(36, 83); progressPrefs.edit().putInt("target_midi", targetMidi).apply(); detectedHz = null; smoothedCents = 0f; targetHeard = false; success = false; message = "Ottava più bassa: ascolta la nota." }
                        TuneKey("+\\nOTTAVA", canChange, Modifier.weight(1f)) { targetMidi = (targetMidi + 12).coerceIn(36, 83); progressPrefs.edit().putInt("target_midi", targetMidi).apply(); detectedHz = null; smoothedCents = 0f; targetHeard = false; success = false; message = "Ottava più alta: ascolta la nota." }
                        TuneKey("−\\nSEMITONO", canChange, Modifier.weight(1f)) { targetMidi = (targetMidi - 1).coerceIn(36, 83); progressPrefs.edit().putInt("target_midi", targetMidi).apply(); detectedHz = null; smoothedCents = 0f; targetHeard = false; success = false; message = "Un semitono sotto: ascolta la nota." }
                        TuneKey("+\\nSEMITONO", canChange, Modifier.weight(1f)) { targetMidi = (targetMidi + 1).coerceIn(36, 83); progressPrefs.edit().putInt("target_midi", targetMidi).apply(); detectedHz = null; smoothedCents = 0f; targetHeard = false; success = false; message = "Un semitono sopra: ascolta la nota." }
                    }

                    // Selezione diretta delle sette note naturali, nella stessa ottava.
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        val scaleNotes = listOf("DO", "RE", "MI", "FA", "SOL", "LA", "SI")
                        val scaleMidi = listOf(0, 2, 4, 5, 7, 9, 11)
                        scaleNotes.forEachIndexed { index, label ->
                            TuneKey(label, !listening && !playingNote, Modifier.weight(1f)) {
                                targetMidi = ((targetMidi / 12) * 12 + scaleMidi[index]).coerceIn(36, 83)
                                progressPrefs.edit().putInt("target_midi", targetMidi).apply()
                                detectedHz = null
                                smoothedCents = 0f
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
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF0A1422)),
                        shape = RoundedCornerShape(18.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = .25f))
                    ) {
                        Column(Modifier.fillMaxWidth().padding(if (compact) 4.dp else 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(message, color = Color.White, fontSize = if (compact) 10.sp else 11.sp, maxLines = 1, textAlign = TextAlign.Center)
                            Spacer(Modifier.height(5.dp))
                            Button(
                                onClick = { if (success) nextNote() else if (listening) stopListening() else startListening() },
                                enabled = success || listening || targetHeard,
                                modifier = Modifier.fillMaxWidth().height(if (compact) 48.dp else 54.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (success) Color(0xFF159B55) else if (listening) Color(0xFFB94B59) else modeAccent,
                                    disabledContainerColor = Color(0xFF414957)
                                ),
                                shape = RoundedCornerShape(13.dp),
                                border = androidx.compose.foundation.BorderStroke(1.5.dp, Color(0xFFFFA6AE)),
                                elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp, disabledElevation = 0.dp)
                            ) {
                                Text(
                                    when {
                                        success -> "»  PROSSIMA NOTA"
                                        listening -> "■  FERMA PROVA"
                                        targetHeard -> "🎤  CANTA E VERIFICA"
                                        else -> "PRIMA ASCOLTA LA NOTA"
                                    },
                                    color = Color.White, fontWeight = FontWeight.Bold, fontSize = if (compact) 12.sp else 14.sp, textAlign = TextAlign.Center, maxLines = 1
                                )
                            }
                        }
                    }
                    }
                    }
                    Text("by M. de Riggi", color = Color.White.copy(alpha = .82f), fontSize = 11.sp, fontWeight = FontWeight.Light, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp))
                }
            }
        }
    }
}

@Composable
private fun IntoniaChallengeScreen(onBack: () -> Unit, simpleMode: Boolean, startWifi: Boolean = false) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var playerCount by remember { mutableIntStateOf(1) }
    var names by remember { mutableStateOf(listOf("Giocatore 1", "Giocatore 2", "Giocatore 3", "Giocatore 4")) }
    var started by remember { mutableStateOf(false) }
    var round by remember { mutableIntStateOf(1) }
    var player by remember { mutableIntStateOf(0) }
    var level by remember { mutableIntStateOf(1) }
    var sequence by remember { mutableStateOf(listOf(60)) }
    var recording by remember { mutableStateOf(false) }
    var heard by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var resultReady by remember { mutableStateOf(false) }
    var seconds by remember { mutableIntStateOf(0) }
    var liveCents by remember { mutableIntStateOf(0) }
    var liveHz by remember { mutableStateOf<Double?>(null) }
    var liveNote by remember { mutableStateOf("--") }
    var activeNoteIndex by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf("Inizia dal primo livello: una nota sola.") }
    var noteResults by remember { mutableStateOf(listOf<Boolean>()) }
    var scores by remember { mutableStateOf(listOf(0,0,0,0)) }
    var levels by remember { mutableStateOf(listOf(1,1,1,1)) }
    var allowed by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) }
    val accent = if (simpleMode) Color(0xFF168BFF) else Color(0xFFFF3048)
    val glow = if (simpleMode) Color(0xFF43B8FF) else Color(0xFFFF5264)
    var wifiMode by remember { mutableStateOf(startWifi) }
    var wifiIp by remember { mutableStateOf("") }
    var wifiStatus by remember { mutableStateOf("Gioca sulla stessa rete Wi-Fi") }
    var wifiPlayers by remember { mutableStateOf(listOf<String>()) }
    var wifiHostIp by remember { mutableStateOf("") }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it }
    DisposableEffect(Unit) { onDispose { LanLobby.close() } }
    val levelNames = listOf("Nota singola", "Due note consecutive", "Tre note consecutive", "Piccola melodia", "Melodia con salti", "Melodia avanzata")
    val count = when(level) { 1 -> 1; 2 -> 2; 3 -> 3; 4 -> 4; 5 -> 5; else -> 6 }
    val noteNames = sequence.joinToString("  →  ") { midiName(it) }

    fun makeSequence(stage: Int): List<Int> {
        val scale = listOf(60,62,64,65,67,69,71,72)
        val length = when(stage) { 1 -> 1; 2 -> 2; 3 -> 3; 4 -> 4; 5 -> 5; else -> 6 }
        val first = scale.random()
        val result = mutableListOf(first)
        repeat(length-1) { index ->
            val step = when(stage) {
                1,2 -> listOf(-2,2,3,-3,4).random()
                3 -> listOf(-4,-2,2,4,5).random()
                4 -> listOf(-3,-2,2,3,4).random()
                else -> listOf(-7,-5,-3,2,4,5,7).random()
            }
            result.add((result.last()+step).coerceIn(55,79))
        }
        return result
    }

    fun playSequence() {
        if (busy || recording || resultReady) return
        busy = true; heard = false
        val sequenceCopy = sequence
        scope.launch(Dispatchers.IO) {
            var track: AudioTrack? = null
            try {
                val rate = 44100
                val noteDuration = 0.72
                val gap = 0.16
                val pcm = ShortArray((rate*(sequenceCopy.size*(noteDuration+gap))).toInt())
                sequenceCopy.forEachIndexed { index, midi ->
                    val hz = 440.0 * 2.0.pow((midi-69)/12.0)
                    val offset = (index*(noteDuration+gap)*rate).toInt()
                    val length = (noteDuration*rate).toInt()
                    for (i in 0 until length) {
                        val t=i.toDouble()/rate
                        val envelope=min((t/.025).coerceIn(0.0,1.0),((noteDuration-t)/.08).coerceIn(0.0,1.0))
                        pcm[offset+i]=(sin(2.0*PI*hz*t)*.25*envelope*Short.MAX_VALUE).toInt().toShort()
                    }
                }
                track=AudioTrack(AudioManager.STREAM_MUSIC,rate,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT,pcm.size*2,AudioTrack.MODE_STATIC)
                track.write(pcm,0,pcm.size); track.play()
                delay((sequenceCopy.size*(noteDuration+gap)*1000).toLong()+150)
            } catch (_: Exception) {
            } finally {
                try { track?.stop() } catch (_: Exception) {}; track?.release()
                withContext(Dispatchers.Main) { busy=false; heard=true; message="Ora ripeti la sequenza nello stesso ordine." }
            }
        }
    }

    fun singSequence() {
        if (!heard || busy || recording || resultReady) return
        if (!allowed) { permission.launch(Manifest.permission.RECORD_AUDIO); return }

        recording=true
        heard=false
        noteResults=listOf()
        liveCents=0
        liveHz=null
        liveNote="--"
        activeNoteIndex=0
        seconds=GAME_NOTE_WINDOW_MS.toInt()/1000
        message="Canta la prima nota: quando è corretta e stabile passerai automaticamente alla successiva."

        val sequenceCopy=sequence
        val toleranceCents=if(level<=3) 65.0 else 45.0
        val noteWindow=GAME_NOTE_WINDOW_MS
        val stableRequiredMs=650L

        scope.launch {
            val capture=launch(Dispatchers.IO) {
                val rate=44100
                val bufferSize=AudioRecord.getMinBufferSize(
                    rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(8192)
                var recorder: AudioRecord?=null
                var audioError: String?=null
                val results=MutableList(sequenceCopy.size) { false }

                try {
                    recorder=AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize*2
                    )
                    if(recorder.state!=AudioRecord.STATE_INITIALIZED) {
                        audioError="Microfono non inizializzato. Controlla il permesso e riprova."
                    } else {
                        recorder.startRecording()
                        // Accumula letture parziali in un frame completo: evita cicli a vuoto
                        // e rende il rilevamento della nota più leggero sui telefoni meno potenti.
                        val readBuffer=ShortArray(2048)
                        val frame=ShortArray(4096)
                        var collected=0
                        var noteIndex=0
                        var noteStartedAt=SystemClock.elapsedRealtime()
                        var inTuneSince: Long?=null
                        var lastUiUpdate=0L

                        while(noteIndex<sequenceCopy.size &&
                            kotlinx.coroutines.currentCoroutineContext().isActive) {
                            val now=SystemClock.elapsedRealtime()
                            val elapsedForNote=now-noteStartedAt
                            val remaining=(noteWindow-elapsedForNote).coerceAtLeast(0L)

                            if(remaining==0L) {
                                // Tempo scaduto: registra la nota come non riconosciuta
                                // e prosegui comunque con la successiva.
                                results[noteIndex]=false
                                noteIndex++
                                inTuneSince=null
                                noteStartedAt=SystemClock.elapsedRealtime()
                                if(noteIndex<sequenceCopy.size) {
                                    withContext(Dispatchers.Main) {
                                        activeNoteIndex=noteIndex
                                        liveHz=null
                                        liveNote="--"
                                        liveCents=0
                                        seconds=(noteWindow/1000L).toInt()
                                        noteResults=results.take(noteIndex)
                                        message="Nota successiva: ${midiName(sequenceCopy[noteIndex])}"
                                    }
                                }
                                continue
                            }

                            val n=recorder.read(readBuffer,0,readBuffer.size,AudioRecord.READ_NON_BLOCKING)
                            if(n<0) {
                                audioError="Il microfono ha interrotto la registrazione. Riprova."
                                break
                            }
                            if(n==0) {
                                delay(10)
                                continue
                            }

                            val copied=min(n,frame.size-collected)
                            readBuffer.copyInto(frame,destinationOffset=collected,startIndex=0,endIndex=copied)
                            collected+=copied
                            if(collected<frame.size) continue

                            // Media di quattro campioni: 1024 campioni a 11.025 Hz.
                            val pitchSamples=DoubleArray(1024) { i ->
                                (frame[i*4].toInt()+frame[i*4+1].toInt()+
                                 frame[i*4+2].toInt()+frame[i*4+3].toInt()) / 4.0 / 32768.0
                            }
                            collected=0
                            val hz=estimatePitch(pitchSamples,rate/4)
                            val sampleTime=SystemClock.elapsedRealtime()

                            if(hz!=null && hz in 65.0..1000.0) {
                                val midi=69.0+12.0*ln(hz/440.0)/ln(2.0)
                                val cents=(midi-sequenceCopy[noteIndex])*100.0
                                val correct=abs(cents)<=toleranceCents

                                if(correct) {
                                    if(inTuneSince==null) inTuneSince=sampleTime
                                } else {
                                    inTuneSince=null
                                }

                                if(sampleTime-lastUiUpdate>=80L) {
                                    lastUiUpdate=sampleTime
                                    withContext(Dispatchers.Main) {
                                        activeNoteIndex=noteIndex
                                        liveHz=hz
                                        liveNote=frequencyToNote(hz)
                                        liveCents=cents.roundToInt().coerceIn(-50,50)
                                        seconds=((noteWindow-(sampleTime-noteStartedAt)+999L)/1000L)
                                            .toInt().coerceAtLeast(0)
                                    }
                                }

                                val heldFor=inTuneSince?.let { sampleTime-it } ?: 0L
                                if(heldFor>=stableRequiredMs) {
                                    results[noteIndex]=true
                                    noteIndex++
                                    inTuneSince=null
                                    noteStartedAt=SystemClock.elapsedRealtime()

                                    withContext(Dispatchers.Main) {
                                        noteResults=results.take(noteIndex)
                                        if(noteIndex<sequenceCopy.size) {
                                            activeNoteIndex=noteIndex
                                            liveHz=null
                                            liveNote="--"
                                            liveCents=0
                                            seconds=(noteWindow/1000L).toInt()
                                            message="✓ Nota riconosciuta! Ora canta ${midiName(sequenceCopy[noteIndex])}."
                                        } else {
                                            message="✓ Tutte le note riconosciute!"
                                        }
                                    }
                                }
                            } else {
                                inTuneSince=null
                                if(sampleTime-lastUiUpdate>=250L) {
                                    lastUiUpdate=sampleTime
                                    withContext(Dispatchers.Main) {
                                        liveHz=null
                                        liveNote="--"
                                        liveCents=0
                                        seconds=((noteWindow-(sampleTime-noteStartedAt)+999L)/1000L)
                                            .toInt().coerceAtLeast(0)
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    audioError="Errore durante l'ascolto del microfono. Riprova."
                } finally {
                    try { recorder?.stop() } catch (_: Exception) {}
                    recorder?.release()
                }

                withContext(Dispatchers.Main) {
                    if(audioError!=null) {
                        recording=false
                        heard=true
                        message=audioError ?: "Errore microfono."
                    } else {
                        noteResults=results.toList()
                        val good=results.count { it }
                        val points=good*1000/sequenceCopy.size
                        scores=scores.toMutableList().also { it[player]+=points }
                        if(good==sequenceCopy.size && level<6) {
                            levels=levels.toMutableList().also {
                                it[player]=max(it[player],level+1)
                            }
                            message="SEQUENZA PERFETTA! +$points punti · livello successivo sbloccato."
                        } else {
                            message=if(good==sequenceCopy.size) {
                                "OTTIMO! Sequenza completata: +$points punti."
                            } else {
                                "Hai riconosciuto $good note su ${sequenceCopy.size}: +$points punti. Riprova per migliorare."
                            }
                        }
                        recording=false
                        resultReady=true
                        heard=true
                    }
                }
            }
            capture.join()
        }
    }

    fun nextTurn() {
        if(round>=10 && player==playerCount-1) { started=false; message="PARTITA TERMINATA! Classifica finale." }
        else {
            if(player==playerCount-1) { player=0; round++ } else player++
            level=levels[player].coerceIn(1,6)
            sequence=makeSequence(level)
            resultReady=false; heard=false; noteResults=listOf()
            message="Tocca a ${names[player]}. Livello ${level}: ${levelNames[level-1]}."
        }
    }

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize()
            .background(Brush.verticalGradient(if (simpleMode) listOf(Color(0xFF063E75), Color(0xFF020711), Color(0xFF031C3A)) else listOf(Color(0xFF650B20), Color(0xFF09030A), Color(0xFF350713))))
            .statusBarsPadding().navigationBarsPadding()
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        val compact = maxHeight < 720.dp
        Column(
            Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 7.dp)
        ) {
            Row(Modifier.fillMaxWidth().height(if (compact) 30.dp else 36.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick=onBack, contentPadding=PaddingValues(horizontal=6.dp, vertical=0.dp)) {
                    Text("‹ INDIETRO", color=Color.White, fontSize=if(compact)11.sp else 13.sp, fontWeight=FontWeight.Bold)
                }
                Spacer(Modifier.weight(1f))
                Text("INTONIA",color=Color.White,fontWeight=FontWeight.Black,fontSize=if(compact)19.sp else 22.sp, letterSpacing=2.sp)
                Spacer(Modifier.weight(1f))
                Text("GIOCO",color=accent,fontWeight=FontWeight.Bold,fontSize=if(compact)10.sp else 12.sp)
            }
            Text("SFIDA MUSICALE PROGRESSIVA",color=accent,fontSize=if(compact)14.sp else 18.sp,fontWeight=FontWeight.Black, letterSpacing=1.sp)

            if(!started) {
                Card(
                    modifier=Modifier.fillMaxWidth().weight(1f),
                    colors=CardDefaults.cardColors(containerColor=Color(0xE6091421)),
                    border=androidx.compose.foundation.BorderStroke(1.5.dp,glow)
                ) {
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(if(compact)8.dp else 12.dp),
                        verticalArrangement=Arrangement.spacedBy(if(compact)7.dp else 9.dp)
                    ) {
                        Text("Da una nota a melodie sempre più difficili",color=Color.White,fontWeight=FontWeight.Bold,fontSize=if(compact)13.sp else 15.sp)
                        Text("Completa le sequenze per sbloccare i livelli successivi.",color=Color.White,fontSize=if(compact)10.sp else 12.sp,maxLines=2)
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                            Button(
                                onClick={wifiMode=false},
                                modifier=Modifier.weight(1f).height(if(compact)34.dp else 38.dp).shadow(6.dp,RoundedCornerShape(12.dp)),
                                colors=ButtonDefaults.buttonColors(containerColor=if(!wifiMode)accent else Color(0xFF263449),contentColor=Color.White),
                                elevation=ButtonDefaults.buttonElevation(defaultElevation=7.dp,pressedElevation=1.dp),
                                shape=RoundedCornerShape(12.dp)
                            ){Text("📱 SUL TELEFONO",fontSize=if(compact)9.sp else 10.sp,fontWeight=FontWeight.Black)}
                            Button(
                                onClick={wifiMode=true},
                                modifier=Modifier.weight(1f).height(if(compact)34.dp else 38.dp).shadow(6.dp,RoundedCornerShape(12.dp)),
                                colors=ButtonDefaults.buttonColors(containerColor=if(wifiMode)accent else Color(0xFF263449),contentColor=Color.White),
                                elevation=ButtonDefaults.buttonElevation(defaultElevation=7.dp,pressedElevation=1.dp),
                                shape=RoundedCornerShape(12.dp)
                            ){Text("📶 WI-FI · 4 DISPOSITIVI",fontSize=if(compact)9.sp else 10.sp,fontWeight=FontWeight.Black)}
                        }
                        if(wifiMode) {
                            Text("UNA PERSONA OSPITA LA PARTITA · FINO A 3 OSPITI",color=glow,fontSize=if(compact)9.sp else 10.sp,fontWeight=FontWeight.Black)
                            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
                                Button(
                                    onClick={
                                        wifiHostIp=LanLobby.startHost(names[0]) { status,players ->
                                            scope.launch(Dispatchers.Main){wifiStatus=status;wifiPlayers=players}
                                        }
                                        wifiStatus=if(wifiHostIp.isNotBlank()) "Stanza attiva · IP $wifiHostIp · porta 47620" else "Connetti il telefono alla rete Wi-Fi e riprova."
                                    },
                                    modifier=Modifier.weight(1f).height(if(compact)34.dp else 38.dp).shadow(7.dp,RoundedCornerShape(12.dp)),
                                    colors=ButtonDefaults.buttonColors(containerColor=accent,contentColor=Color.White),
                                    elevation=ButtonDefaults.buttonElevation(defaultElevation=8.dp,pressedElevation=1.dp),
                                    shape=RoundedCornerShape(12.dp)
                                ){Text("CREA STANZA",fontSize=if(compact)9.sp else 10.sp,fontWeight=FontWeight.Black)}
                                OutlinedTextField(
                                    value=wifiIp,onValueChange={wifiIp=it},
                                    modifier=Modifier.weight(1.2f).height(if(compact)62.dp else 66.dp),
                                    singleLine=true,label={Text("IP host",fontSize=9.sp)},
                                    textStyle=androidx.compose.ui.text.TextStyle(fontSize=12.sp)
                                )
                                Button(
                                    onClick={
                                        wifiStatus="Connessione in corso..."
                                        LanLobby.join(wifiIp.trim(),names[0]) { status,players ->
                                            scope.launch(Dispatchers.Main){wifiStatus=status;wifiPlayers=players}
                                        }
                                    },
                                    modifier=Modifier.height(if(compact)34.dp else 38.dp).shadow(7.dp,RoundedCornerShape(12.dp)),
                                    colors=ButtonDefaults.buttonColors(containerColor=accent,contentColor=Color.White),
                                    elevation=ButtonDefaults.buttonElevation(defaultElevation=8.dp,pressedElevation=1.dp),
                                    shape=RoundedCornerShape(12.dp),
                                    contentPadding=PaddingValues(horizontal=8.dp)
                                ){Text("ENTRA",fontSize=if(compact)9.sp else 10.sp,fontWeight=FontWeight.Black)}
                            }
                            Text(wifiStatus,color=Color.White,fontSize=if(compact)9.sp else 10.sp,maxLines=2)
                            if(wifiPlayers.isNotEmpty()) Text("CONNESSI: "+wifiPlayers.joinToString("  ·  "),color=glow,fontSize=if(compact)9.sp else 10.sp,fontWeight=FontWeight.Bold,maxLines=2)
                        } else {
                            Text("GIOCATORI · STESSO TELEFONO",color=accent,fontWeight=FontWeight.Bold,fontSize=11.sp)
                        }
                        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                            (1..4).forEach { n ->
                                Button(
                                    onClick={playerCount=n},
                                    modifier=Modifier.weight(1f).height(if(compact)36.dp else 42.dp),
                                    contentPadding=PaddingValues(0.dp),
                                    colors=ButtonDefaults.buttonColors(containerColor=if(playerCount==n)accent else Color(0xFF263449),contentColor=Color.White),
                                    elevation=ButtonDefaults.buttonElevation(defaultElevation=8.dp, pressedElevation=2.dp)
                                ) { Text(n.toString(),fontWeight=FontWeight.Black) }
                            }
                        }
                        repeat(playerCount){i->
                            OutlinedTextField(
                                value=names[i],
                                onValueChange={v->names=names.toMutableList().also{it[i]=v}},
                                label={Text("Giocatore "+(i+1),fontSize=10.sp)},
                                singleLine=true,
                                modifier=Modifier.fillMaxWidth().height(if(compact)62.dp else 66.dp),
                                textStyle=androidx.compose.ui.text.TextStyle(fontSize=if(compact)14.sp else 15.sp)
                            )
                        }
                        Button(
                            onClick={
                                scores=listOf(0,0,0,0);levels=listOf(1,1,1,1);round=1;player=0;level=1;sequence=makeSequence(1)
                                started=true;resultReady=false;heard=false;noteResults=listOf();liveHz=null;liveCents=0;activeNoteIndex=0
                                message="Inizia ${names[0]}: ascolta la prima nota."
                            },
                            modifier=Modifier.fillMaxWidth().height(if(compact)44.dp else 50.dp).shadow(10.dp,RoundedCornerShape(16.dp)).border(1.5.dp,glow,RoundedCornerShape(16.dp)),
                            colors=ButtonDefaults.buttonColors(containerColor=accent,contentColor=Color.White),
                            elevation=ButtonDefaults.buttonElevation(defaultElevation=10.dp,pressedElevation=2.dp),
                            shape=RoundedCornerShape(16.dp)
                        ){Text("▶ INIZIA · LIVELLO 1",fontWeight=FontWeight.Black)}
                    }
                }
            } else {
                Card(
                    modifier=Modifier.fillMaxWidth().weight(1f),
                    colors=CardDefaults.cardColors(containerColor=Color(0xFF071321)),
                    border=androidx.compose.foundation.BorderStroke(2.dp,Brush.verticalGradient(listOf(Color.White.copy(alpha=.85f),glow,accent.copy(alpha=.3f))))
                ) {
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(if(compact)7.dp else 10.dp),
                        horizontalAlignment=Alignment.CenterHorizontally,
                        verticalArrangement=Arrangement.spacedBy(if(compact)3.dp else 5.dp)
                    ) {
                        Text("TURNO $round / 10  ·  LIVELLO $level",color=accent,fontWeight=FontWeight.Bold,fontSize=if(compact)11.sp else 13.sp)
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                            (0 until playerCount).forEach { index ->
                                val active = index == player
                                Card(
                                    Modifier.weight(1f),
                                    colors=CardDefaults.cardColors(containerColor=if(active) accent.copy(alpha=.28f) else Color(0xFF142238)),
                                    shape=RoundedCornerShape(11.dp),
                                    border=androidx.compose.foundation.BorderStroke(if(active) 2.dp else 1.dp, if(active) glow else Color.White.copy(alpha=.22f))
                                ) {
                                    Column(Modifier.fillMaxWidth().padding(vertical=5.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                                        Text("G${index+1}",color=Color.White,fontWeight=FontWeight.Black,fontSize=if(compact)10.sp else 12.sp)
                                        Text(if(active) "ORA" else names[index].take(7),color=if(active) glow else Color.White.copy(alpha=.8f),fontSize=8.sp,maxLines=1)
                                    }
                                }
                            }
                        }
                        Text(names[player],color=Color.White,fontSize=if(compact)17.sp else 21.sp,fontWeight=FontWeight.Black,maxLines=1)
                        Text(levelNames[level-1],color=Color.White,fontSize=if(compact)11.sp else 13.sp,fontWeight=FontWeight.Bold)
                        Text(noteNames,color=Color.White,fontSize=if(sequence.size>4)if(compact)17.sp else 21.sp else if(compact)23.sp else 29.sp,fontWeight=FontWeight.Black,maxLines=1)
                        Text("ASCOLTA E RIPETI LE NOTE NELL'ORDINE",color=Color.White.copy(alpha=.8f),fontSize=if(compact)9.sp else 11.sp)
                        if(recording) Text("CANTA ORA · $seconds",color=accent,fontSize=if(compact)14.sp else 17.sp,fontWeight=FontWeight.Black)

                        Card(
                            modifier=Modifier.fillMaxWidth(),
                            colors=CardDefaults.cardColors(containerColor=Color(0xFF020A15)),
                            border=androidx.compose.foundation.BorderStroke(2.dp,Brush.verticalGradient(listOf(Color.White.copy(alpha=.7f),if(recording)glow else accent,Color.Transparent)))
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(if(compact)4.dp else 6.dp),
                                horizontalAlignment=Alignment.CenterHorizontally,
                                verticalArrangement=Arrangement.spacedBy(1.dp)
                            ) {
                                Text(
                                    if(recording) "OBIETTIVO: ${midiName(sequence.getOrElse(activeNoteIndex){sequence.first()})}" else "ACCORDATORE VOCALE",
                                    color=accent,fontWeight=FontWeight.Black,fontSize=if(compact)10.sp else 12.sp
                                )
                                Wometer(cents=if(recording)liveCents else 0,inTune=recording && liveHz!=null && abs(liveCents)<=12,compact=true)
                                Text(
                                    if(!recording) "Il tuner si attiva mentre canti" else if(liveHz==null) "NON RILEVO LA NOTA · CANTA PIÙ VICINO AL MICROFONO" else "$liveNote  ·  ${"%.1f".format(liveHz)} Hz  ·  ${if(liveCents < -5) "BASSO" else if(liveCents > 5) "ALTO" else "CENTRATO"}",
                                    color=if(recording && liveHz!=null && abs(liveCents)<=12)Color(0xFF52F58A) else Color.White,
                                    fontSize=if(compact)10.sp else 12.sp,fontWeight=FontWeight.Bold,maxLines=1
                                )
                            }
                        }
                        Text(
                            if(recording) "Segui la lancetta: avvicinati al centro." else message,
                            color=if(resultReady)Color(0xFF70F0A0)else Color.White,
                            fontWeight=FontWeight.Bold,fontSize=if(compact)10.sp else 12.sp,
                            textAlign=TextAlign.Center,maxLines=2
                        )
                        if(noteResults.isNotEmpty()) {
                            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                noteResults.forEachIndexed{i,ok->Text("${i+1}: ${if(ok)"✓" else "✕"}",color=if(ok)Color(0xFF70F0A0)else Color(0xFFFF6577),fontWeight=FontWeight.Black,fontSize=11.sp)}
                            }
                        }
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                            Button(
                                onClick={playSequence()},enabled=!busy&&!recording&&!resultReady,
                                modifier=Modifier.weight(1f).height(if(compact)44.dp else 52.dp).shadow(13.dp,RoundedCornerShape(16.dp)).border(2.dp,Brush.verticalGradient(listOf(Color.White.copy(alpha=.9f),glow,accent)),RoundedCornerShape(16.dp)),
                                contentPadding=PaddingValues(horizontal=4.dp,vertical=0.dp),
                                colors=ButtonDefaults.buttonColors(containerColor=accent.copy(alpha=.92f)),
                                elevation=ButtonDefaults.buttonElevation(defaultElevation=10.dp,pressedElevation=1.dp)
                            ){Text(if(busy)"ASCOLTA..." else "♫ ASCOLTA",fontSize=if(compact)10.sp else 12.sp,fontWeight=FontWeight.Black,maxLines=1)}
                            Button(
                                onClick={singSequence()},enabled=heard&&!recording&&!busy&&!resultReady,
                                modifier=Modifier.weight(1f).height(if(compact)44.dp else 52.dp).shadow(13.dp,RoundedCornerShape(16.dp)).border(2.dp,Brush.verticalGradient(listOf(Color.White.copy(alpha=.95f),glow,accent)),RoundedCornerShape(16.dp)),
                                contentPadding=PaddingValues(horizontal=4.dp,vertical=0.dp),
                                colors=ButtonDefaults.buttonColors(containerColor=accent),
                                elevation=ButtonDefaults.buttonElevation(defaultElevation=12.dp,pressedElevation=1.dp)
                            ){Text(if(recording)"CANTA..." else "🎤 RIPETI",fontSize=if(compact)10.sp else 12.sp,fontWeight=FontWeight.Black,maxLines=1)}
                        }
                        if(resultReady) {
                            Button(
                                onClick={nextTurn()},
                                modifier=Modifier.fillMaxWidth().height(if(compact)40.dp else 46.dp).shadow(8.dp,RoundedCornerShape(14.dp)).border(1.dp,glow,RoundedCornerShape(14.dp)),
                                colors=ButtonDefaults.buttonColors(containerColor=accent)
                            ){Text("PROSSIMO TURNO →",fontWeight=FontWeight.Black)}
                        }
                    }
                }
            }

            Card(
                modifier=Modifier.fillMaxWidth(),
                colors=CardDefaults.cardColors(containerColor=Color(0xFF071321)),
                border=androidx.compose.foundation.BorderStroke(1.5.dp,Brush.verticalGradient(listOf(Color.White.copy(alpha=.75f),accent,Color.Transparent)))
            ) {
                Column(Modifier.fillMaxWidth().padding(if(compact)6.dp else 8.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    Text("CLASSIFICA",color=accent,fontWeight=FontWeight.Black,fontSize=if(compact)10.sp else 12.sp)
                    if(started) {
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                            (0 until playerCount).sortedByDescending{scores[it]}.forEachIndexed{rank,i->
                                Column(Modifier.weight(1f),horizontalAlignment=Alignment.CenterHorizontally) {
                                    Text("${rank+1}° ${names[i]}",color=Color.White,fontSize=if(compact)9.sp else 10.sp,maxLines=1)
                                    Text("${scores[i]} pt",color=accent,fontWeight=FontWeight.Bold,fontSize=if(compact)9.sp else 10.sp)
                                }
                            }
                        }
                    } else {
                        Text("1.000 punti per ogni nota corretta · 6 livelli progressivi",color=Color.White,fontSize=if(compact)10.sp else 11.sp,maxLines=2)
                    }
                }
            }
            Text("by M. de Riggi",color=Color.White.copy(alpha=.8f),fontSize=if(compact)10.sp else 12.sp)
        }
    }
}

@Composable
private fun VoxTrainWelcomeScreen(
    onSimple: () -> Unit,
    onProfessional: () -> Unit,
    onChallenge: () -> Unit,
    onWifi: () -> Unit
) {
    var showInfo by remember { mutableStateOf(false) }
    var showGuide by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    val blue = Color(0xFF079BFF)
    val red = Color(0xFFFF174C)
    val gold = Color(0xFFFFB51B)
    val cyan = Color(0xFF00DCCB)

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF020916), Color(0xFF06162B), Color(0xFF020711))))
            .statusBarsPadding().navigationBarsPadding()
    ) {
        val compact = maxHeight < 760.dp
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = if(compact) 5.dp else 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(if(compact) 7.dp else 10.dp)
        ) {
            // Hero / identity: contenuto compatto e centrato per evitare il taglio del titolo sui telefoni.
            Card(
                modifier = Modifier.fillMaxWidth().weight(if(compact) 1.12f else 1.28f),
                shape = RoundedCornerShape(26.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF061A35)),
                border = androidx.compose.foundation.BorderStroke(2.dp, Brush.verticalGradient(listOf(Color(0xFF9DEBFF), blue, Color(0xFF064B9B)))),
                elevation = CardDefaults.cardElevation(defaultElevation = 18.dp)
            ) {
                Box(
                    Modifier.fillMaxSize()
                        .background(Brush.verticalGradient(listOf(Color(0xFF0B4E91), Color(0xFF061A35), Color(0xFF020916))))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(0.dp)
                    ) {
                        Text("▂▅▇▅▂", color=Color(0xFF00D9FF), fontSize=if(compact)20.sp else 25.sp, fontWeight=FontWeight.Black, letterSpacing=5.sp, maxLines=1)
                        Text("🎙️", fontSize=if(compact)36.sp else 44.sp, lineHeight=if(compact)38.sp else 46.sp)
                        Text("INTONIA", color=Color.White, fontSize=if(compact)30.sp else 36.sp, lineHeight=if(compact)34.sp else 40.sp, fontWeight=FontWeight.Black, letterSpacing=2.sp, maxLines=1)
                        Text("ALLENATORE VOCALE · CORALE FRATRES", color=Color(0xFFDCEBFF), fontSize=if(compact)8.sp else 9.sp, lineHeight=if(compact)10.sp else 11.sp, fontWeight=FontWeight.SemiBold, letterSpacing=.7.sp, textAlign=TextAlign.Center, maxLines=1)
                    }
                }
            }

            HomeNeonTile(
                title="SEMPLICE",
                subtitle="Allenamento libero, note e intonazione",
                symbol="♫",
                accent=blue,
                compact=compact,
                modifier=Modifier.weight(.72f),
                onClick=onSimple
            )
            HomeNeonTile(
                title="PROFESSIONALE",
                subtitle="Precisione di nota, ottava e semitono",
                symbol="▥",
                accent=red,
                compact=compact,
                modifier=Modifier.weight(.72f),
                onClick=onProfessional
            )
            HomeNeonTile(
                title="GIOCA LA SFIDA",
                subtitle="1–4 giocatori · livelli e classifica",
                symbol="🏆",
                accent=gold,
                compact=compact,
                modifier=Modifier.weight(.72f),
                onClick=onChallenge
            )
            HomeNeonTile(
                title="MULTIPLAYER Wi-Fi",
                subtitle="Gioca con 2, 3 o 4 dispositivi sulla stessa rete",
                symbol="⌁",
                accent=cyan,
                compact=compact,
                modifier=Modifier.weight(.72f),
                onClick=onWifi
            )

            Row(
                Modifier.fillMaxWidth().weight(if(compact) .58f else .62f),
                horizontalArrangement=Arrangement.spacedBy(8.dp)
            ) {
                HomeUtilityTile("ⓘ", "INFO", blue, Modifier.weight(1f), compact) { showInfo=true }
                HomeUtilityTile("▤", "GUIDA RAPIDA", Color(0xFF00C9FF), Modifier.weight(1f), compact) { showGuide=true }
                HomeUtilityTile("⚙", "IMPOSTAZIONI", Color(0xFF8DA8C8), Modifier.weight(1f), compact) { showSettings=true }
            }
            Text("by M. de Riggi", color=Color(0xFFD9E7F8), fontSize=if(compact)11.sp else 13.sp, fontWeight=FontWeight.SemiBold, letterSpacing=1.sp)
        }

        if(showInfo) {
            AlertDialog(
                onDismissRequest={showInfo=false},
                containerColor=Color(0xFF07182C),
                title={Text("INFO – COME FUNZIONA",color=Color.White,fontWeight=FontWeight.Black)},
                text={
                    Column(
                        Modifier.heightIn(max=maxHeight*.68f).verticalScroll(rememberScrollState()),
                        verticalArrangement=Arrangement.spacedBy(10.dp)
                    ) {
                        Text("COS’È INTONIA",color=Color(0xFF55D8FF),fontWeight=FontWeight.Black)
                        Text("È un allenatore vocale che ti aiuta a migliorare l’intonazione, riconoscere e cantare le note, con esercizi, giochi e sfide singole o in gruppo.",color=Color.White)
                        Text("MODALITÀ DISPONIBILI",color=Color(0xFF55D8FF),fontWeight=FontWeight.Black)
                        Text("• Semplice: esercizi guidati, ascolta e canta la nota.\n• Professionale: controllo preciso di nota, ottava e semitono.\n• Gioca la Sfida: metti alla prova il tuo orecchio musicale.\n• Multiplayer Wi-Fi: sfida fino a 4 giocatori sulla stessa rete.",color=Color.White)
                        Text("COME FUNZIONA IL GIOCO",color=Color(0xFF55D8FF),fontWeight=FontWeight.Black)
                        Text("1. Ascolta la nota proposta.\n2. Cantala nel tempo disponibile (5–8 secondi).\n3. Il tuner mostra in tempo reale se sei Basso, Giusto o Alto.\n4. Se la nota è corretta, passi automaticamente alla successiva.",color=Color.White)
                        Text("IL TUNER",color=Color(0xFF55D8FF),fontWeight=FontWeight.Black)
                        Text("La lancetta si sposta in base alla frequenza della voce: punta al centro verde per intonare correttamente.",color=Color.White)
                    }
                },
                confirmButton={TextButton(onClick={showInfo=false}){Text("CHIUDI",color=Color(0xFF55D8FF),fontWeight=FontWeight.Black)}}
            )
        }
        if(showGuide) {
            AlertDialog(
                onDismissRequest={showGuide=false},
                containerColor=Color(0xFF07182C),
                title={Text("GUIDA RAPIDA",color=Color.White,fontWeight=FontWeight.Black)},
                text={
                    Column(Modifier.heightIn(max=maxHeight*.68f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        Text("1 · Scegli SEMPLICE o PROFESSIONALE.",color=Color.White)
                        Text("2 · Premi ASCOLTA LA NOTA e memorizza il suono.",color=Color.White)
                        Text("3 · Canta una vocale mantenuta vicino al microfono.",color=Color.White)
                        Text("4 · Segui il tuner: BASSO significa salire, ALTO significa scendere, GIUSTO significa nota centrata.",color=Color.White)
                        Text("5 · Nella sfida, ascolta la sequenza e ripeti le note in ordine. La nota corretta viene confermata e il gioco avanza.",color=Color.White)
                        Text("6 · Per il multiplayer, tutti i telefoni devono essere collegati alla stessa rete Wi-Fi.",color=Color.White)
                    }
                },
                confirmButton={TextButton(onClick={showGuide=false}){Text("HO CAPITO",color=Color(0xFF55D8FF),fontWeight=FontWeight.Black)}}
            )
        }
        if(showSettings) {
            AlertDialog(
                onDismissRequest={showSettings=false},
                containerColor=Color(0xFF07182C),
                title={Text("IMPOSTAZIONI AUDIO",color=Color.White,fontWeight=FontWeight.Black)},
                text={
                    Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        Text("Per il riconoscimento vocale, consenti a INTONIA l’accesso al microfono quando richiesto.",color=Color.White)
                        Text("Suggerimento: usa un ambiente tranquillo e tieni il telefono a circa 20–40 cm dalla bocca.",color=Color(0xFF9FEAFF))
                        Text("La modalità multiplayer richiede che i dispositivi siano sulla stessa rete Wi-Fi.",color=Color.White)
                    }
                },
                confirmButton={TextButton(onClick={showSettings=false}){Text("CHIUDI",color=Color(0xFF55D8FF),fontWeight=FontWeight.Black)}}
            )
        }
    }
}

@Composable
private fun HomeNeonTile(
    title: String,
    subtitle: String,
    symbol: String,
    accent: Color,
    compact: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Card(
        modifier=modifier.fillMaxWidth().shadow(18.dp,RoundedCornerShape(23.dp)).clickable(onClick=onClick),
        shape=RoundedCornerShape(23.dp),
        colors=CardDefaults.cardColors(containerColor=Color(0xFF07152A)),
        border=androidx.compose.foundation.BorderStroke(if(compact)2.dp else 2.5.dp, Brush.verticalGradient(listOf(Color.White.copy(alpha=.95f),accent,accent.copy(alpha=.35f)))),
        elevation=CardDefaults.cardElevation(defaultElevation=12.dp)
    ) {
        Row(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(listOf(Color.White.copy(alpha=.10f),accent.copy(alpha=.98f),accent.copy(alpha=.76f),Color(0xFF07152A),Color(0xFF020711)))
            ).border(1.2.dp,Brush.verticalGradient(listOf(Color.White,Color.White.copy(alpha=.58f),accent.copy(alpha=.72f),Color.Transparent)),RoundedCornerShape(22.dp)).padding(horizontal=if(compact)10.dp else 14.dp, vertical=if(compact)4.dp else 7.dp),
            verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(12.dp)
        ) {
            Text(symbol,color=Color.White,fontSize=if(compact)27.sp else 33.sp,fontWeight=FontWeight.Black)
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.Center) {
                Text(title,color=Color.White,fontSize=if(compact)15.sp else 18.sp,fontWeight=FontWeight.Black,maxLines=1)
                Text(subtitle,color=Color(0xFFE0EDFF),fontSize=if(compact)9.sp else 11.sp,maxLines=2,lineHeight=if(compact)11.sp else 13.sp)
            }
            Text("›",color=accent,fontSize=if(compact)25.sp else 30.sp,fontWeight=FontWeight.Black)
        }
    }
}

@Composable
private fun HomeUtilityTile(
    symbol: String,
    label: String,
    accent: Color,
    modifier: Modifier = Modifier,
    compact: Boolean,
    onClick: () -> Unit
) {
    Card(
        modifier=modifier.fillMaxHeight().shadow(10.dp,RoundedCornerShape(17.dp)).clickable(onClick=onClick),
        shape=RoundedCornerShape(17.dp),
        colors=CardDefaults.cardColors(containerColor=Color(0xFF06172D)),
        border=androidx.compose.foundation.BorderStroke(1.8.dp,Brush.verticalGradient(listOf(Color.White.copy(alpha=.9f),accent,accent.copy(alpha=.25f)))),
        elevation=CardDefaults.cardElevation(defaultElevation=9.dp)
    ) {
        Column(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(accent.copy(alpha=.72f),Color(0xFF06172D),Color(0xFF020711)))).padding(4.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
            Text(symbol,color=accent,fontSize=if(compact)22.sp else 27.sp,fontWeight=FontWeight.Black)
            Text(label,color=Color.White,fontSize=if(compact)8.sp else 9.sp,fontWeight=FontWeight.Black,maxLines=1,textAlign=TextAlign.Center)
        }
    }
}

@Composable
private fun Wometer(cents: Int, inTune: Boolean, compact: Boolean) {
    val animatedCents by androidx.compose.animation.core.animateFloatAsState(
        targetValue = cents.toFloat(),
        animationSpec = androidx.compose.animation.core.tween(
            durationMillis = 150,
            easing = androidx.compose.animation.core.FastOutSlowInEasing
        ),
        label = "intonation-meter-needle"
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
        val angle = Math.toRadians(180.0 + ((animatedCents.coerceIn(-50f, 50f) + 50f) / 100f * 180f).toDouble())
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
    // Voice pitch detector based on normalized autocorrelation.
    // Accepts shorter AudioRecord reads instead of silently returning no note.
    if (input.size < 1024 || sampleRate <= 0) return null

    val x = input.copyOf()
    val mean = x.average()
    var energy = 0.0
    for (i in x.indices) {
        x[i] -= mean
        energy += x[i] * x[i]
    }
    val rms = sqrt(energy / x.size)
    if (rms < 0.0025) return null

    // Search the vocal range; target notes in the game sit comfortably inside it.
    val minLag = max(2, sampleRate / 1000)
    val maxLag = min(sampleRate / 55, x.size / 2)
    if (maxLag <= minLag + 3) return null

    val correlations = DoubleArray(maxLag + 2)
    for (lag in minLag..maxLag) {
        var cross = 0.0
        var leftEnergy = 0.0
        var rightEnergy = 0.0
        val limit = x.size - lag
        for (i in 0 until limit) {
            val a = x[i]
            val b = x[i + lag]
            cross += a * b
            leftEnergy += a * a
            rightEnergy += b * b
        }
        val denominator = sqrt(leftEnergy * rightEnergy)
        correlations[lag] = if (denominator > 1e-12) cross / denominator else 0.0
    }

    var globalPeak = 0.0
    for (lag in minLag..maxLag) {
        if (correlations[lag] > globalPeak) globalPeak = correlations[lag]
    }
    if (globalPeak < 0.35) return null

    // Pick the first strong local peak to reduce octave errors from harmonics.
    val threshold = max(0.48, globalPeak * 0.88)
    var chosenLag = -1
    for (lag in (minLag + 1) until maxLag) {
        val value = correlations[lag]
        if (value >= threshold &&
            value >= correlations[lag - 1] &&
            value >= correlations[lag + 1]) {
            chosenLag = lag
            break
        }
    }
    if (chosenLag < 0) {
        for (lag in minLag..maxLag) {
            if (chosenLag < 0 || correlations[lag] > correlations[chosenLag]) chosenLag = lag
        }
    }
    if (chosenLag < 0 || correlations[chosenLag] < 0.35) return null

    // Parabolic interpolation between neighboring correlation peaks.
    val left = correlations[chosenLag - 1]
    val center = correlations[chosenLag]
    val right = correlations[chosenLag + 1]
    val denominator = left - 2.0 * center + right
    val correction = if (abs(denominator) > 1e-12) {
        (0.5 * (left - right) / denominator).coerceIn(-0.5, 0.5)
    } else 0.0
    val refinedLag = chosenLag + correction
    if (refinedLag <= 0.0) return null
    val frequency = sampleRate.toDouble() / refinedLag
    return frequency.takeIf { it in 65.0..1000.0 }
}
