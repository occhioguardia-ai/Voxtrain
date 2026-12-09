# VOXTRAIN – prototipo Android 0.1.0

Prima versione di prova: riconoscimento della frequenza fondamentale della voce tramite microfono e confronto con una nota obiettivo.

## Requisiti
- Android Studio recente
- JDK 17
- Android SDK 35
- Telefono Android con microfono

## Compilazione automatica
Il workflow GitHub Actions compila l'APK di debug a ogni push sul ramo main. Al termine, apri Actions, seleziona l'esecuzione completata e scarica l'artefatto **VOXTRAIN-debug-APK**.

## Funzioni presenti
- Schermata iniziale VOXTRAIN.
- Nota obiettivo modificabile per semitoni, da C3 a B4.
- Richiesta del permesso microfono.
- Stima della frequenza fondamentale tramite autocorrelazione.
- Indicazione se alzare o abbassare la voce e scostamento in cent.

## Limiti del prototipo
Questa è una base tecnica da testare, non una versione finale. La stima può confondersi con armoniche, rumore, accompagnamento musicale o voci molto soffiate. Nelle prossime iterazioni aggiungeremo calibrazione, stabilità della nota nel tempo, guida audio della nota, esercizi e test su voci reali.

Build automatica iniziale avviata tramite push.
