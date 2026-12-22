# Requisiti Funzionali — App Coro Parrocchiale

## 1. Obiettivo e Contesto d'Uso
Applicazione Android nativa con interfaccia touch ad alto contrasto e tasti grandi, per programmare ed eseguire le basi musicali (MIDI e MP3) durante la Santa Messa, sostituendo la postazione PC con vanBasco.

- **Utenti:** 1–2 operatori del coro (la stessa persona programma la messa e lancia le basi).
- **Uscita audio:** cavo jack / adattatore USB-C collegato direttamente all'impianto audio della chiesa.
- **Distribuzione:** installazione diretta (APK / Android Studio), nessun login, nessun Play Store, funzionamento **100% offline**.
- **Dispositivi:** layout adattivo edge-to-edge per smartphone (anche con caratteri di sistema grandi), tablet e desktop con scorciatoie da tastiera.

## 2. Parti della Messa (Rito Romano — Messale Italiano)
Catalogo completo delle 18 fasi liturgiche (configurabili messa per messa) più fasi personalizzate e **13 preset liturgici** (*Feriale*, *Domenicale*, *Solenne*, *Avvento/Quaresima*, *Natale*, *Palme*, *Pentecoste/Corpus Domini*, *Giovedì Santo*, *Venerdì Santo*, *Veglia Pasquale*, *Pasqua*, *Matrimonio*, *Esequie/Funerale*) oltre ai **preset personalizzati salvabili**:
1. Canto d'Ingresso *(default attiva)*
2. Aspersione
3. Atto Penitenziale / Signore pietà (Kyrie)
4. Gloria *(default attiva)*
5. Salmo Responsoriale *(default attiva)*
6. Sequenza
7. Acclamazione al Vangelo (Alleluia / Lode e onore) *(default attiva)*
8. Credo
9. Preghiera dei Fedeli
10. Offertorio (Presentazione dei doni) *(default attiva)*
11. Santo (Sanctus) *(default attiva)*
12. Acclamazione all'Anamnesi (Mistero della fede)
13. Amen solenne (Dossologia)
14. Padre Nostro
15. Agnello di Dio (Agnus Dei)
16. Comunione *(default attiva, tipicamente multi-brano)*
17. Dopo la Comunione / Ringraziamento
18. Canto Finale / Congedo *(default attiva)*

## 3. Requisiti Principali
- **Libreria da cartella (SAF):** selezione di una cartella sul dispositivo con indicizzazione automatica ricorsiva di `.mid`, `.midi`, `.kar`, `.mp3`, `.wav`, `.m4a`, `.ogg`, `.flac`, ricerca rapida e filtri. Include brani di prova integrati.
- **Impostazioni per brano salvate come default in libreria** (e sovrascrivibili per la singola messa):
  - Durata sfumatura (`0,5–15 s`)
  - Punto di attacco (`mm:ss`, con anteprima audio e cattura al volo)
  - Cambio tonalità (`-12..+12` semitoni; nei MIDI preserva il canale 10 percussioni)
  - Volume relativo brano (`20%–150%`)
- **Modalità Programmazione:** una messa attiva alla volta, preset liturgici e preset utente salvabili (con fasi e brani), attivazione/disattivazione fasi, più brani per fase, salvataggio automatico.
- **Modalità Esecuzione:** tasti grandi ad alto contrasto, schermo sempre acceso, avvio manuale dei brani successivi (nessun loop né concatenazione), monitor volume sistema.
- **Protezione tocchi accidentali:** pressione prolungata (default `450 ms`, regolabile `300–800 ms`) con barra di riempimento e vibrazione su Avvia, Sfuma, Stop immediato e Uscita; blocco mutuo degli altri brani durante la riproduzione.
- **Motore audio MIDI + Audio:** sintetizzatore nativo **FluidSynth v2.6.2** (256 voci, riverbero/chorus, 48 kHz nativo, cache RAM, limiter $C^1$) con banco suoni General MIDI `TimGM6mb.sf2` pronto all'uso + possibilità di importare banchi `.sf2` / `.sf3` personalizzati (con link diretti a banchi gratuiti); ExoPlayer per MP3/WAV/FLAC; sfumatura fluida, micro-rampa anti-click sullo stop e servizio Foreground durante la riproduzione.
- **Controllo Mixer RØDECaster Pro II:** integrazione USB HID nativa con connessione automatica su porta USB 1, rilevamento del canale musica `USB 1 (Main)`, automazione Muto/Unmute per brano (`mixerConfigJson`) e protezione delle casse Monitor.

## 4. Karaoke Live e Gestione Testi (v2.0)
- **Server integrato e client multipiattaforma:** l'app di regia espone un server HTTP + WebSocket (RFC 6455) in puro Kotlin sulla rete Wi-Fi locale (porta predefinita `8845`, con fallback automatico in caso di conflitto) gestito da *Foreground Service* dedicato (`dataSync`). I coristi (Android e iOS) accedono tramite **QR Code** aprendo la **Web App / PWA** offline senza installare applicazioni aggiuntive.
- **Esperienza corista:** tema scuro OLED anti-abbagliamento di default, dimensione caratteri regolabile localmente (`A−`/`A+`), cambio tema locale, mantenimento schermo attivo (*Wake Lock*), riconnessione WebSocket automatica e oscuramento automatico in attesa o su comando **Oscura schermi** dalla regia.
- **Gestione testi a 4 livelli (con cache Room `song_lyrics`):**
  1. **Sillaba/parola (`SYLLABLE`):** estrazione diretta da file `.kar`/MIDI (meta-eventi `0x05`/`0x01`, tempo map `0x51`, encoding UTF-8 / Windows-1252) o Enhanced LRC.
  2. **Riga per riga (`LINE`):** file sidecar `.lrc` indicizzati dalla cartella libreria e ricerca online integrata su **LRCLIB** salvata localmente per l'uso offline; supporto offset manuale `±5,0 s`.
  3. **Testo statico (`STATIC`):** sidecar `.txt` o inserimento/modifica manuale, con scorrimento autonomo su ogni dispositivo client.
  4. **Assente (`NONE`):** visualizzazione di fase liturgica, titolo del canto e anteprima del brano `PROSSIMO`.
- **Sincronizzazione e predisposizione Fase 2:** le anteprime in cuffia/programmazione non vengono mai trasmesse ai coristi; il clock è allineato al punto di attacco (`startOffsetMs`) con invio del testo una tantum e tick leggeri via WebSocket. Il protocollo JSON `v1` include ruoli (`CHOIR`/`ASSEMBLY`) e fase liturgica su interfaccia di trasporto astratta (`KaraokeTransport`), pronta per un futuro **Relay Cloud** per l'assemblea.
- **Sicurezza e pairing:** token di sessione rigenerabile via QR, salvataggio dei dispositivi registrati (`karaoke_clients` con hash SHA-256 del token) e blocco/rimozione immediata dalla console live.
