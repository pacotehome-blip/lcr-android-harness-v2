package com.pa.lcrdemo;
 
import androidx.appcompat.app.AppCompatActivity;
import androidx.documentfile.provider.DocumentFile;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.fragment.app.FragmentTransaction;

import android.app.PendingIntent;
import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.pm.PackageManager;
import android.os.Build;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.UUID;

import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.net.Uri;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import android.view.MotionEvent;
import android.view.View;
import android.widget.*;

import com.google.android.material.tabs.TabLayout;
import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;

import com.pa.lcr.lcp.ApiFacade;
import com.pa.lcr.lcp.ApiServer;
import com.pa.lcr.lcp.LcpLink;
import com.pa.lcr.lcp.Lc3Link;
import com.pa.lcr.lcp.MultiRegisterApiFacadeImpl;
import com.pa.lcr.lcp.RegisterSessionManager;
import com.pa.lcr.lcp.DeliveryController;
import com.pa.lcr.lcp.log.LogBus;
import com.pa.lcr.lcp.storage.DeliveryDb;
import com.pa.lcr.lcp.storage.LcrDeliveryStatusDb;
import com.pa.lcr.lcp.storage.DeliveryLogStore;
import com.pa.lcrdemo.dataverse.DeliverySyncScheduler;
import com.pa.lcrdemo.auth.MsalTokenProvider;

// ✅ Option A: runtime transport manager
import com.pa.lcr.lcp.transport.MediaTransportManager;


import com.pa.lcr.lcp.transport.TransportIo;
import com.pa.lcr.lcp.transport.TransportSnapshot;
import com.pa.lcr.lcp.transport.TransportStatus;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * MAIN (clean UI) = infrastructure:
 * - Scan USB + Ouvrir/Ping USB => UNE session UsbSession
 * - TO/FROM + Ajouter/Focus TAB
 * - Scan registres (autoritaire) => reset tabs + rebuild
 * - Tabs registres (RegisterTabFragment)
 * - Log global MAIN (LogBus)
 *
 * API-Face => Start/Stop + Backup DB
 *
 * ⚠️ PRINCIPE ARCHITECTURAL (confirmé 21 août 2026, demande Paul —
 * "l'apk ne doit en aucun cas être dépendant d'internet") : TOUTE la
 * chaîne registre — connexion, livraison, impression, scan produits,
 * tous les tabs — DOIT fonctionner intégralement SANS connexion internet,
 * en tout temps, sans exception. Confirmé par test terrain réel (21 août
 * 2026) : session complète (connexions, scan produits, réimpression) avec
 * ZÉRO réseau disponible toute la durée — aucun blocage, aucun gel,
 * aucune dégradation du cœur de l'app.
 *
 * Ce qui PEUT dépendre du réseau (Dataverse, MSAL/token, WO-DETECT) :
 *   - Doit TOUJOURS s'exécuter sur un thread séparé (jamais le thread UI)
 *   - Doit TOUJOURS échouer proprement et silencieusement en cas d'absence
 *     réseau (log + repli local, jamais une exception qui remonte)
 *   - Ne doit JAMAIS être sur le chemin critique d'aucune action registre
 *     (connexion, armement, livraison, impression) — ces actions ne
 *     doivent jamais attendre après un appel réseau pour progresser
 *
 * Voir MsalTokenProvider.acquireTokenSilentFromWorker() — déjà conforme
 * (thread de travail séparé, callbacks, jamais de blocage). Toute
 * NOUVELLE fonctionnalité touchant Dataverse/réseau doit suivre le même
 * patron — vérifier ce principe avant d'ajouter un appel réseau
 * quelconque n'importe où dans le chemin de connexion/livraison.
 */

public class MainActivity extends AppCompatActivity {

    // Persistance de LogBus: un seul listener par processus (voir onCreate()).
    private static com.pa.lcr.lcp.storage.LogBusStore logBusPersistStore;
    private static LogBus.Listener logBusPersistListener;

    public static final String ACTION_USB_PERMISSION = "com.pa.lcrdemo.USB_PERMISSION";

    
    // ✅ Reçu de l\'API (MultiRegisterApiFacadeImpl.notifyNodeSeenFull)
    private static final String ACTION_NODE_SEEN = "com.pa.lcrdemo.ACTION_NODE_SEEN";
    private UsbManager usbManager;
    private final List<UsbDevice> usbDevices = new ArrayList<>();
    private UsbSerialPort usbPort; // cache local (la vérité = UsbSession.getPort())

    // ===== Tabs / Pages (TOP: MAIN / API-Face / CONFIGURE) =====
    private TabLayout tabLayout;
    private View pageMain;
    private View pageApiFace;
    private View pageConfigure;
    private View pageSupport;
    private EditText edtSupportTicketFilter;
    private EditText edtSupportSerialFilter;
    private EditText edtSupportNodeFilter;
    // ✅ AJOUTÉ (7 août 2026, demande Paul — "un espace pour chercher par
    // mot-clé genre firmware") — recherche libre sur le texte complet de
    // chaque événement Support.
    private EditText edtSupportKeywordFilter;
    private TextView txtSupportCount;
    // ✅ AJOUTÉ (11 août 2026, demande Paul — "une note dynamique du niveau
    // de support")
    private TextView txtSupportNote;
    private CheckBox chkSupportErrorsOnly;
    // ✅ AJOUTÉ (11 août 2026, demande Paul — "filtrer par
    // ERROR/WARN/CONNECT/DISCONNECT/TEST/INFO")
    private android.widget.Spinner spnSupportLevelFilter;
    // ✅ (ajouté 3 août 2026, demande Paul : "copier-coller l'ensemble des lignes") —
    // conserve la dernière liste chargée pour que le bouton Copier puisse la sérialiser
    // en texte, sans avoir à re-requêter la BD.
    private final java.util.List<String> lastSupportHeaders = new java.util.ArrayList<>();
    private final java.util.List<String> lastSupportDetails = new java.util.ArrayList<>();
    // ✅ (ajouté 3 août 2026, demande Paul : "je veux faire une sélection") — positions
    // cochées en mode sélection, réinitialisé à chaque nouveau chargement de la liste.
    private final java.util.Set<Integer> supportSelectedPositions = new java.util.HashSet<>();
    private boolean supportSelectionMode = false;
    private TextView txtSupportDiagnosis;
    private TextView txtSupportRestoreStatus;
    private ListView listSupportEvents;
    private EditText edtSupportValidatedBy;
    private View rowSupportIncident;
    private java.util.List<com.pa.lcr.lcp.diagnostic.DiagnosticMatch> lastSupportMatches
            = new java.util.ArrayList<>();

    // ===== CONFIGURE UI (status + BT) =====
    private TextView txtMediaActive;
    private TextView txtNodesActive;
    private Spinner spnBtBonded;
    private Button btnBtRefresh;
    private Button btnBtConnect;
    private Button btnBtDisconnect;
    private TextView txtBtStatus;

    // ✅ BT Signal UI
    private Button btnBtSignalScan;
    private TextView txtBtSignalResult;
    
    // ===== CONFIGURE: Scan registres (par média) =====
    private Button btnScanUsbRegs;
    private TextView txtUsbRegsFound;
    private Button btnScanBtRegs;
    private TextView txtBtRegsFound;
    private Button btnScanWifiRegs;
    private TextView txtWifiRegsFound;
    private android.widget.LinearLayout containerKnownTcp;
    private android.widget.EditText edtTcpNode;
    private android.widget.EditText edtTcpOctet1, edtTcpOctet2, edtTcpOctet3, edtTcpOctet4;
    private TextView txtTcpSubnetDetected;
    private android.widget.EditText edtTcpPort;
    private Button btnTcpConnect;
    private TextView txtTcpStatus;

    // ===== CONFIGURE: Ajout manuel (2 registres par média) =====
    private EditText edtUsbNode1, edtUsbNode2;
    private TextView txtUsbSerial1, txtUsbSerial2;
    private Button btnUsbConnect1, btnUsbConnect2;

    private EditText edtBtNode1, edtBtNode2;
    private TextView txtBtSerial1, txtBtSerial2;
    private Button btnBtConnect1, btnBtConnect2;
    // ===== BT runtime (paired-only) =====
    private static final int REQ_ENABLE_BT = 9103;
    
    // ✅ Android 9 (API 28) : permission Storage legacy pour écrire dans /Download
    //private static final int REQ_STORAGE_LEGACY = 9104;
    //private final ExecutorService btExec = Executors.newSingleThreadExecutor();
    private static final int REQ_STORAGE_LEGACY = 9104;
    private static final int REQ_LOCATION_BT_SIGNAL = 9105; // ✅ BT signal scan
    private final ExecutorService btExec = Executors.newSingleThreadExecutor();
    private BluetoothAdapter btAdapter;
    private final List<BluetoothDevice> btBonded = new ArrayList<>();
    private ArrayAdapter<String> btAdapterUi;
    private BluetoothSocket btSocket;
    private InputStream btIn;
    private OutputStream btOut;
    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    // ===== Media profile store =====
    private com.pa.lcr.lcp.storage.MediaProfileStore mediaProfileStore;

    // ✅ Option A: runtime transport manager + dernier MAC connecté
    private MediaTransportManager mediaTransportManager;
    private String lastBtMac = null;

    // ===== API-Face UI =====
    private TextView txtApiStatus;
    private TextView txtApiUrl;
    private Button btnApiStart;
    private Button btnApiStop;
    private Button btnDbBackup;

    // ===== API runtime =====
    private static final int API_PORT = 8765;
    // ⚠️ LEGACY — non utilisé (aucun appelant de getApiServer()). Le vrai
    // ApiServer actif tourne dans LcrHttpService. Conservé le temps du
    // retrait complet du bouton API legacy.
    private ApiServer apiServer;
    public ApiServer getApiServer() { return apiServer; }
    private DeliveryLogStore deliveryStore;
    private DeepLinkHandler deepLinkHandler; // ✅ Gestion deep link Field Service

    // ✅ Getters publics pour DeepLinkHandler
    public BluetoothAdapter getBtAdapter() { return btAdapter; }

    /**
     * ✅ FIX (2026-07-29) : expose le DeepLinkHandler pour que le diagnostic de
     * reconnexion puisse relancer la livraison après succès.
     *
     * Sans cet accès, le chemin RegisterTabFragment.surErreurConnexion →
     * validerConnexion → lancerDiagnosticForce utilisait la surcharge à 4
     * arguments, qui passe deepLinkHandler=null. Le diagnostic réussissait, le
     * tab passait Connected-Ready, mais lancerLivraison() n'était jamais appelé
     * — donc aucune reprise de la livraison et aucun dialog Continuer/Annuler
     * (ce dialog vit dans DeepLinkHandler.lancerLivraison()).
     *
     * Peut retourner null si appelé avant onCreate/initialisation — les
     * appelants doivent le tolérer.
     */
    public DeepLinkHandler getDeepLinkHandler() { return deepLinkHandler; }

    // ✅ WebView Field Service — pour écrire dans localStorage avant finish()
    public android.webkit.WebView getFieldServiceWebView() {
        try {
            // Chercher le WebView actif dans les fragments visibles
            androidx.fragment.app.FragmentManager fm = getSupportFragmentManager();
            for (androidx.fragment.app.Fragment f : fm.getFragments()) {
                if (f != null && f.getView() != null) {
                    android.webkit.WebView wv = f.getView().findViewWithTag("lcr_webview");
                    if (wv != null) return wv;
                    // Chercher récursivement
                    wv = findWebView(f.getView());
                    if (wv != null) return wv;
                }
            }
            // Fallback — chercher dans la vue principale
            return findWebView(getWindow().getDecorView());
        } catch (Exception e) {
            android.util.Log.w("MainActivity", "getFieldServiceWebView ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "MainActivity.getFieldServiceWebView", e); } catch (Exception ignored) {}
            return null;
        }
    }

    private android.webkit.WebView findWebView(android.view.View root) {
        if (root instanceof android.webkit.WebView) return (android.webkit.WebView) root;
        if (root instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                android.webkit.WebView found = findWebView(vg.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }
    public String getLastBtMac() { return lastBtMac; }
    public MediaTransportManager getMediaTransportManager() { return mediaTransportManager; }
    public Handler getUiHandler() { return ui; }
    public DeliveryLogStore getDeliveryStore() { return deliveryStore; }
    public void updateBtStatusText(String text) {
        if (txtBtStatus != null) txtBtStatus.setText(text);
    }
    public void onBtConnectedFromDeepLink(BluetoothSocket socket,
                                           java.io.InputStream in,
                                           java.io.OutputStream out,
                                           String mac) {
        btSocket  = socket;
        btIn      = in;
        btOut     = out;
        lastBtMac = mac;
        if (mediaTransportManager != null) {
            android.bluetooth.BluetoothDevice dev = btAdapter.getRemoteDevice(mac);
            mediaTransportManager.onBtConnected(dev, socket, in, out, "DEEPLINK");
        }
    }

    // ===================== MAIN UI (USB + Scan) =====================
    private Spinner spnUsbDevices;
    private Button btnScanUsb;
    private Button btnPingUsb;
    private Button btnQuit;
    private TextView txtActiveNode;
    // ===================== Scan registres (exec) =====================
    private final ExecutorService scanExec = Executors.newSingleThreadExecutor();
    private final List<NodeScanItem> nodeItems = new ArrayList<>();
    // ===================== Tabs registres =====================
    private TabLayout tabRegisters;
    private View registerContainer;

    // ✅ Multi-media tabs: unique par (media,node,serial)
    private static final class TabSpec {
        final String tabKey;       // ex: BT:250:1234
        final String mediaShort;   // BT / USB / —
        final String transportKey; // TransportIo.getKey() best-effort
        final int node;
        final int from;
        final String serialId;
        final boolean isLc3;
        String qtySuffix; // " | N=.. G=.."

        TabSpec(String tabKey, String mediaShort, String transportKey, int node, int from, String serialId) {
            this(tabKey, mediaShort, transportKey, node, from, serialId, false);
        }

        TabSpec(String tabKey, String mediaShort, String transportKey, int node, int from, String serialId, boolean isLc3) {
            this.tabKey = tabKey;
            this.mediaShort = mediaShort;
            this.transportKey = transportKey;
            this.node = node;
            this.from = from;
            this.serialId = serialId;
            this.isLc3 = isLc3;
        }
    }



    // tabKey -> spec
    // ✅ FIX (6 août 2026, demande Paul — balayage systématique, classe de
    // bug "concurrence") — LinkedHashMap n'est PAS thread-safe, alors que
    // cette map est touchée depuis plusieurs threads (scan USB, deep link,
    // BT, reconnexion auto, tous en arrière-plan) en plus du thread UI.
    // Comparer à apiRidToPath/apiFirstJobRid/apiJobSeen un peu plus bas, qui
    // utilisent déjà ConcurrentHashMap — le code sait gérer ça correctement
    // ailleurs, juste pas ici, malgré que ce soit l'état central des tabs.
    // Collections.synchronizedMap() protège chaque opération individuelle
    // (put/get/remove) tout en conservant l'ordre d'insertion de
    // LinkedHashMap (important pour l'ordre d'affichage des tabs). Reste un
    // point d'attention : itérer avec "for (... : tabsByKey.values())"
    // nécessite toujours un bloc synchronized(tabsByKey) autour de
    // l'itération elle-même pour être complètement sûr — non fait
    // systématiquement partout, à surveiller si un ConcurrentModification
    // apparaît en test.
    private final Map<String, TabSpec> tabsByKey = Collections.synchronizedMap(new LinkedHashMap<>());
    // ✅ AJOUTÉ (7 août 2026, demande Paul — logs dupliqués malgré le fix
    // onDestroyView) — anti-rebond pour upsertRegisterTabFromScan(), voir
    // commentaire complet sur son utilisation.
    private final Map<String, Long> upsertTabDebounceMap = new java.util.concurrent.ConcurrentHashMap<>();
    // ✅ AJOUTÉ (10 août 2026) — voir commentaire complet sur son utilisation
    // dans upsertRegisterTabFromScan() et removeTabAndFragment().
    private volatile long lastSuccessfulTabCreationMs = 0L;

    // ✅ (4 août 2026) — accesseur read-only pour DeepLinkHandler : permet de
    // savoir, AVANT upsertRegisterTabFromScan(), si un tab existait déjà pour
    // cette clé (utilisé pour décider s'il faut attendre le scan auto produits).
    public boolean tabExists(String tabKey) {
        return tabsByKey.containsKey(tabKey);
    }
    // ✅ AJOUTÉ (12 août 2026) — diagnostic pour tracer un vrai
    // mésappariement de clé, plutôt que de deviner. Retourne les clés
    // RÉELLEMENT présentes dans tabsByKey au moment de l'appel.
    public String debugDumpTabKeys() {
        try {
            synchronized (tabsByKey) { return tabsByKey.keySet().toString(); }
        } catch (Exception e) { return "?"; }
    }
    // regKey(node#serial) -> tabKey courant (clear ciblé si migre de média)
    // ✅ FIX (6 août 2026) — même raison que tabsByKey ci-dessus.
    private final Map<String, String> regKeyToTabKey = Collections.synchronizedMap(new LinkedHashMap<>());

    private String currentTabKey = null;
    // ✅ AJOUTÉ (14 sept 2026) — suivi minimal pour éviter qu'un deuxième
    // appel à upsertRegisterTabFromScan() pour le MÊME deep link à froid
    // ne réactive le même tab une deuxième fois (voir le correctif dans
    // upsertRegisterTabFromScan() lui-même).
    private String lastTabActivatedKey = null;
    private long lastTabActivatedAtMs = 0L;
    // ✅ FIX CRITIQUE (7 août 2026, demande Paul — "trouve moi le pourquoi
    // j'ai une erreur avec le status" — camion P142) — trouvé une vraie
    // boucle de rétroaction : le nettoyage périodique (syncTabsFromActiveSessions)
    // retire l'ancien tab "unknown" juste AVANT d'ajouter le vrai tab —
    // faisant tomber le compte de tabs à zéro un très court instant. Mon
    // fix du 5 août ("reconnexion auto quand plus de tab") se déclenchait
    // sur CHAQUE occurrence de ce zéro transitoire, pas seulement une vraie
    // perte totale — créant des dizaines de cycles ajout/suppression/
    // reconnexion par seconde (confirmé : ~15-20 cycles en moins d'une
    // seconde dans le log P142). Ce refroidissement empêche une nouvelle
    // tentative de se déclencher si une vient déjà de se produire très
    // récemment.
    private volatile long lastAutoReconnectAttemptMs = 0L;
    // ✅ AJOUTÉ (10 août 2026, demande Paul) — annulation propre de la
    // validation candidat par candidat, voir validerCandidats().
    private volatile boolean candidatsAnnules = false;
    // ✅ CORRIGÉ (21 août 2026, demande Paul — "à l'ouverture de l'apk...
    // je suis obligé d'aller dans configure... connect lcp") — un simple
    // booléen qui reste coincé à true POUR TOUJOURS si un seul chemin de
    // code oublie de le remettre à false est un mauvais design — impossible
    // à garantir sans faille sur un fichier de cette taille. Remplacé par
    // un horodatage avec EXPIRATION AUTOMATIQUE : même si quelque chose
    // empêche le reset explicite (bug futur, chemin d'exception imprévu),
    // ça se répare tout seul après 60 secondes maximum — jamais bloqué
    // "pour toujours" comme un booléen pourrait l'être.
    private volatile long validationEnCoursDepuisMs = 0L;
    private static final long VALIDATION_EN_COURS_EXPIRATION_MS = 60_000;

    public boolean isValidationEnCours() {
        long depuis = validationEnCoursDepuisMs;
        if (depuis == 0L) return false;
        if (System.currentTimeMillis() - depuis > VALIDATION_EN_COURS_EXPIRATION_MS) {
            android.util.Log.w("MainActivity", "isValidationEnCours: expiré après "
                + VALIDATION_EN_COURS_EXPIRATION_MS + "ms — traité comme false, "
                + "peu importe la cause du blocage (filet de sécurité auto-réparant)");
            validationEnCoursDepuisMs = 0L; // se nettoie lui-même
            return false;
        }
        return true;
    }
    private static final long AUTO_RECONNECT_COOLDOWN_MS = 3000;
    // ✅ FIX (7 août 2026, demande Paul — "si on voit qu'il entre en série
    // comme ça, arrête et affiche l'écran de passer par Configure") — un
    // simple délai (ci-dessus) ralentit la boucle mais ne l'arrête pas
    // vraiment — si le déclencheur physique (ex. déconnexions BT répétées
    // sur P142) persiste, la boucle continuerait indéfiniment, juste plus
    // lentement. Ce compteur détecte le PATRON de boucle lui-même (plusieurs
    // tentatives rapprochées malgré le refroidissement) et coupe
    // complètement l'automatique — plus de nouvelle tentative tant que
    // l'utilisateur n'a pas agi manuellement depuis Configure.
    private volatile int autoReconnectStreakCount = 0;
    private volatile long autoReconnectStreakWindowStartMs = 0L;
    private static final int AUTO_RECONNECT_STREAK_LIMIT = 4;
    private static final long AUTO_RECONNECT_STREAK_WINDOW_MS = 30000;
    private volatile boolean autoReconnectCircuitBroken = false;
    // ✅ AJOUTÉ (11 août 2026, demande Paul — "continue à analyser le tab
    // pour voir pourquoi j'ai un refresh") — trouvé via logcat :
    // "syncTabs: 1 session(s) connue(s)" dupliqué au même instant. Tracé
    // jusqu'à onStart() — un vrai cas limite Android (onStart() peut se
    // déclencher deux fois de suite sans onStop() entre les deux, dans
    // certains scénarios de lien profond/multi-fenêtres, particulièrement
    // documenté sur Samsung) — registerReceiver(usbUiReceiver) s'ajoutait
    // alors une deuxième fois, sans jamais être nettoyé si onStop() ne
    // se déclenche qu'une seule fois derrière, causant potentiellement
    // CHAQUE diffusion USB/BT reçue en double. Cette garde rend
    // onStart()/onStop() idempotents face à un double appel.
    // ✅ AJOUTÉ (11 août 2026, demande Paul — "voir dans Support un lien
    // entre onStart et onStop, comme on a fait avec d'autres") — même
    // principe que [CONNEXION]/[DÉCONNEXION] et [DÉBUT-LIVRAISON]/
    // [FIN-LIVRAISON] : relie les deux événements entre eux.
    private volatile long lastOnStopTs = 0L;
    private volatile boolean usbUiReceiverRegistered = false;
    private String visibleRegFragmentTag = null; // fragment visible dans registerContainer

    private int currentRegNode = -1; // node actif (fallback pour logs API)
    /** ✅ 10 nov 2026 — copie statique du node actif (onglet affiché), lue par l'API HTTP d'impression (/v1/print/text). */
    private static volatile int sNodeActif = -1;
    public static int nodeActif() { return sNodeActif; }

    // ===== LOG GLOBAL (MAIN) =====
    private CheckBox cbShowLog;
    private View logPanel;
    private TextView txtLog;
    private ScrollView logScroll;
    private Button btnClearLog;
    private Button btnCopyLog;
    private Button btnScrollDown;
    private CheckBox cbTxRx;
    private CheckBox cbLogTs;
    private boolean logTsEnabled = false;
    private long mainLogViewSinceMs = 0L;
    private final Handler ui = new Handler(Looper.getMainLooper());
    // ✅ FIX : garde-fou anti-concurrence — empêche finalizeTcpRegisterTab()
    // de tourner deux fois EN MÊME TEMPS pour le même transport. Sans ça, un
    // 2e appel (ex: connexion manuelle + auto-connect presque simultanés)
    // pouvait interférer avec la sonde LC3 du 1er, la faire échouer à tort,
    // et tomber dans la boucle LCR-II 1..250 (lente, ~plusieurs secondes,
    // pour rien) — voire créer un onglet erroné selon ce que la boucle lit.
    private final java.util.Set<String> tcpFinalizeInProgress =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final long MAIN_LOG_REFRESH_MIN_MS = 250;
    private long lastMainLogRefreshMs = 0L;
    private boolean mainLogRefreshPending = false;

    private final Map<Integer, String> apiRidToPath = new ConcurrentHashMap<>();
    private final Set<Integer> apiFirstJobRid = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Set<String> apiJobSeen = Collections.newSetFromMap(new ConcurrentHashMap<>());

    
    // ✅ Guard switch média (CONFIGURE): bloque probes/IO pendant ~800ms
    private volatile long mediaSwitchGuardUntilMs = 0L;
    // =========================
    // ✅ 1 ligne courte par action (log global)
    // =========================
    private void logMedia1(String msg) {
        logUi(null, "[MEDIA] " + msg);
    }

    private static Integer parseRid(String line) {
        try {
            int i = line.indexOf("[RID=");
            if (i < 0) return null;
            int j = line.indexOf("]", i);
            if (j < 0) return null;
            String n = line.substring(i + 5, j).trim();
            return Integer.parseInt(n);
        } catch (Exception e) {
            return null;
        }
    }

    private static String parseReqPath(String line) {
        try {
            int k = line.indexOf(" REQ ");
            if (k < 0) return null;
            String tail = line.substring(k + 5);
            String[] parts = tail.split(" ");
            if (parts.length < 2) return null;
            return parts[1].trim();
        } catch (Exception e) {
            return null;
        }
    }

    private static String extractJobIdFromPath(String path) {
        if (path == null) return null;
        String pfx = "/v1/delivery/job/";
        if (!path.startsWith(pfx)) return null;
        return path.substring(pfx.length()).trim();
    }

    private static boolean isJobDoneRespLine(String line) {
        return line != null && line.contains("\"msg\":\"Job: 1 - DONE\"");
    }

    private static Integer extractNodeFromPath(String path) {
        if (path == null) return null;
        int k = path.indexOf("lcrnode_dec=");
        if (k < 0) return null;
        int start = k + "lcrnode_dec=".length();
        int end = start;
        while (end < path.length()) {
            char c = path.charAt(end);
            if (c < '0' || c > '9') break;
            end++;
        }
        try {
            return Integer.parseInt(path.substring(start, end));
        } catch (Exception ignore) {
            return null;
        }
    }

    private final BroadcastReceiver usbUiReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String a = intent.getAction();
            if (a == null) return;

            if (UsbReceiver.ACTION_USB_READY.equals(a)) {
                UsbSerialPort p = UsbSession.getPort();
                if (p != null) onUsbPortReady(p);

            } else if (UsbReceiver.ACTION_USB_DETACHED.equals(a)) {
                onUsbDetached();

            } else if (ACTION_USB_PERMISSION.equals(a)) {
                // ✅ Permission USB accordée/refusée
                try {
                    boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                    if (!granted) {
                        logUi(null, "Permission USB refusée");
                        return;
                    }
                    logUi(null, "Permission USB accordée");
                    // IMPORTANT: le replug crée souvent un port stale -> reset puis rescan + open
                    resetUsbState("PERMISSION_GRANTED");
                    scanUsb();
                    openSelectedUsb();
                } catch (Exception ignored) {}

            } else if (ACTION_NODE_SEEN.equals(a)) {
                // ✅ Reçu de /register/connect-auto (BT ou USB) -> upsert tab (anti-doublon + migration média)
                try {
                    int node = intent.getIntExtra("node", 0);
                    int from = intent.getIntExtra("from", 255);
                    String serial = intent.getStringExtra("serial");
                    String transportKey = intent.getStringExtra("transport");

                    if (node < 1 || node > 250) return;

                    serial = (serial != null) ? serial.trim() : "";
                    if (!isPlausibleSerial(serial)) {
                        logUi(null, "NODE_SEEN ignoré: serial invalide: " + serial + " (node=" + node + ")");
                        return;
                    }

                    if (transportKey == null) transportKey = "";
                    transportKey = transportKey.trim();
                    if (transportKey.isEmpty()) {
                        // fallback best-effort
                        transportKey = MediaTransportManager.getActiveKeyStatic();
                        if (transportKey == null) transportKey = "";
                    }

                    // Focus intelligent (ne vole pas le focus inutilement)
                    String regKey = regKeyOf(node, serial);
                    String oldTabKey = regKeyToTabKey.get(regKey);
                    String mediaShort = mediaShortFromTransportKey(transportKey);
                    String newTabKey = tabKeyOf(mediaShort, node, serial);

                    boolean focus = (currentTabKey == null)
                            || (oldTabKey != null && oldTabKey.equals(currentTabKey))
                            || newTabKey.equals(currentTabKey);

                    // ✅ Utilise la mécanique existante (migration média incluse)
                    upsertRegisterTabFromScan(transportKey, node, from, serial, focus);

                    // Rafraîchir label (OFF/READY)
                    final String k = tabKeyOf(mediaShortFromTransportKey(transportKey), node, serial);
                    ui.postDelayed(() -> refreshOneTabMediaStatus(k), 80);

                } catch (Exception ignored) {}

            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(a)) {
                onUsbDetached();
                resetUsbState("SYS_DETACHED");

            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(a)) {
                // rescan seulement, l'ouverture se fait via Open/Ping
                try { scanUsb(); } catch (Exception ignored) {}
            }
        }
    };

    private final LogBus.Listener mainLogListener = e -> scheduleMainLogRefresh();


    private static boolean accesFichiersDemandeCeProcessus = false;

    /**
     * Les backups JSON de livraison ne sont relus après une réinstallation qu'avec « Accès à tous les
     * fichiers ». Android retire cette permission à la désinstallation : on la redemande, une fois par
     * lancement, tant qu'elle manque (un seul toucher, aucune action pendant une livraison).
     */
    private void demanderAccesFichiersSiAbsent() {
        try {
            if (accesFichiersDemandeCeProcessus) return;
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return;
            if (android.os.Environment.isExternalStorageManager()) return;
            accesFichiersDemandeCeProcessus = true;
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                try {
                    if (isFinishing() || isDestroyed()) return;
                    new android.app.AlertDialog.Builder(this)
                        .setTitle("Accès aux fichiers requis")
                        .setMessage("Pour retrouver une livraison en cours après une mise à jour ou une réinstallation, "
                            + "Filgo-Registre doit pouvoir lire ses sauvegardes dans Téléchargements.\n\n"
                            + "Touchez « Autoriser », puis activez « Autoriser l'accès pour gérer tous les fichiers ».")
                        .setPositiveButton("Autoriser", (d, w) -> {
                            try {
                                Intent it = new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                    Uri.parse("package:" + getPackageName()));
                                startActivity(it);
                            } catch (Exception e1) {
                                try { startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)); }
                                catch (Exception ignored) {}
                            }
                        })
                        .setNegativeButton("Plus tard", null)
                        .show();
                } catch (Exception ignored) {}
            }, 4000L);
        } catch (Exception ignored) {}
    }

    // ✅ AJOUTÉ (18 déc 2026, demande Paul) — "voir dans l'écran principal si je suis en PROD ou en DEV, etc.".
    // Pastille colorée dans l'en-tête : DEV vert, QA bleu, STAGING orange, PROD rouge. Relue toutes les 3 s :
    // un deeplink (orgurl) ou le choix manuel peut changer l'environnement pendant que l'écran est ouvert.
    private final android.os.Handler envBadgeHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable envBadgeRunnable = new Runnable() {
        @Override public void run() {
            majBadgeEnvironnement();
            if (!isFinishing() && !isDestroyed()) envBadgeHandler.postDelayed(this, 3000L);
        }
    };

    private void majBadgeEnvironnement() {
        try {
            TextView badge = findViewById(R.id.txtEnvBadge);
            if (badge == null) return;
            String env = com.pa.lcrdemo.config.LcrConfig.getEnvironmentName(this);
            String nom = env == null ? "?" : env.trim().toUpperCase(java.util.Locale.ROOT);
            int couleur;
            switch (nom) {
                case "PROD":    couleur = 0xFFC62828; break;
                case "STAGING": couleur = 0xFFEF6C00; break;
                case "QA":      couleur = 0xFF1565C0; break;
                case "DEV":     couleur = 0xFF2E7D32; break;
                default:        couleur = 0xFF616161; break;
            }
            if (!nom.contentEquals(badge.getText())) badge.setText(nom);
            android.graphics.drawable.GradientDrawable fond = new android.graphics.drawable.GradientDrawable();
            fond.setColor(couleur);
            fond.setCornerRadius(24f);
            badge.setBackground(fond);
        } catch (Exception ignored) {}
    }

    @Override
    protected void onResume() {
        super.onResume();
        majBadgeEnvironnement();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        demanderAccesFichiersSiAbsent();
        setContentView(R.layout.activity_main);
        ACTIVE_INSTANCE = this;
        envBadgeHandler.post(envBadgeRunnable);
        // ✅ AJOUTÉ (17 nov 2026, demande Paul) — détection auto sans résultat au node 250 : PROPOSER la recherche.
        com.pa.lcr.lcp.MultiRegisterApiFacadeImpl.setRechercheSuggereeListener(rechercheSuggereeListener);

        // ✅ AJOUTÉ (24 août 2026, demande Paul — "un moyen pour savoir
        // quel version nous sommes rendu dans l'apk après chaque commit")
        // — affiche le hash git court + horodatage du build, capturés
        // automatiquement à la compilation (voir app/build.gradle).
        try {
            TextView txtVersionBuild = findViewById(R.id.txtVersionBuild);
            if (txtVersionBuild != null) {
                txtVersionBuild.setText("build: " + BuildConfig.GIT_COMMIT + "  —  " + BuildConfig.BUILD_TIMESTAMP);
            }
            TextView txtVersionBuildMain = findViewById(R.id.txtVersionBuildMain);
            if (txtVersionBuildMain != null) {
                txtVersionBuildMain.setText("build: " + BuildConfig.GIT_COMMIT + "  —  " + BuildConfig.BUILD_TIMESTAMP);
            }
        } catch (Exception ignored) {}

        // ✅ Reset guard diagnostic au démarrage
        com.pa.lcrdemo.RegisterConnectionHelper.resetDiagnostic();

        usbManager = (UsbManager) getSystemService(USB_SERVICE);

        bindUi();
        wireUi();
        // ✅ AJOUTÉ (28 août 2026, demande Paul — "sur android 15, il faut
        // que j'aille dans l'onglet configure... si je ne fais pas ça le
        // tab ne s'autoinitialise pas") — trouvé : BLUETOOTH_CONNECT
        // (requise depuis Android 12) n'était JAMAIS demandée avant que
        // l'utilisateur ne navigue manuellement vers l'onglet Configure
        // (index 2) — seul endroit qui appelait ensureBtConnectPermission().
        // Si l'auto-init tentait d'utiliser le BT avant cette visite
        // manuelle, la permission n'avait jamais été accordée. Demandée
        // ici, dès le démarrage de l'app, avant toute tentative
        // d'auto-init — même fonction déjà existante, juste appelée plus
        // tôt.
        ensureBtConnectPermission();
        refreshKnownTcpList();
        refreshDetectedSubnet();
        initUiDefaults();
        setupTabsTop();

        // ✅ Démarrage automatique Field Service
        if (getSharedPreferences("filgo_prefs", MODE_PRIVATE)
                .getBoolean("auto_launch_fs", false)) {
            startActivity(new Intent(this, FieldServiceActivity.class));
        }

        // CONFIGURE: media + bluetooth


        // CONFIGURE: media + bluetooth
        mediaProfileStore = new com.pa.lcr.lcp.storage.MediaProfileStore(this);
        btAdapter = BluetoothAdapter.getDefaultAdapter();

        // ✅ Option A: manager runtime multi-transport
        mediaTransportManager = MediaTransportManager.get(this);

        deliveryStore = new DeliveryLogStore(this);
 // ✅ Android 9: demander la permission storage (une seule fois) pour /Download
 ensureLegacyStoragePermissionForDownloads(true);
        deliveryStore.purgeOlderThanDaysAsync(7);
        deepLinkHandler = new DeepLinkHandler(this, deliveryStore, btExec);

        // ✅ WorkManager — vide la queue offline Dataverse quand réseau disponible
        DeliverySyncScheduler.schedulePeriodic(this);

        // ✅ (demandé 31 juillet 2026, suite à la perte du ticket 10898) : le worker
        // périodique attend jusqu'à 15 minutes (minimum imposé par Android pour
        // PeriodicWorkRequest — pas un choix arbitraire du code). Ce callback réagit
        // IMMÉDIATEMENT dès que le réseau redevient disponible, sans attendre le prochain
        // cycle du minuteur — réduit la fenêtre de risque entre une livraison PENDING et
        // sa synchronisation réelle.
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                android.net.NetworkRequest req = new android.net.NetworkRequest.Builder()
                        .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build();
                cm.registerNetworkCallback(req, new android.net.ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(android.net.Network network) {
                        android.util.Log.i("NetworkSync", "Réseau disponible — déclenchement sync immédiat");
                        DeliverySyncScheduler.triggerNow(getApplicationContext());
                    }
                });
            }
        } catch (Exception e) {
            android.util.Log.w("NetworkSync", "registerNetworkCallback ERR (non-bloquant): " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "MainActivity.registerNetworkCallback", e); } catch (Exception ignored) {}
        }

        // ✅ AJOUTÉ (21 sept 2026, demande Paul — "il faut prendre le
        // fichier json running_flowing ou le json de fin de livraison...
        // les apporter dans la table pending afin de les avoir dans
        // Dataverse au prochain sync") — jusqu'ici, restoreAllAsync()
        // (déjà existante, testée) n'était déclenchée que manuellement
        // via Support. Déclenche maintenant automatiquement au
        // démarrage SEULEMENT si la table locale est vraiment vide
        // (BD vierge, réinstall, ou vidée pour un test) — jamais sinon,
        // pour ne jamais interférer avec une table déjà en usage normal.
        // Importe TOUT (respecte le vrai sync_status du JSON — voir
        // restoreAllAsync) — une ligne déjà SYNCED n'est jamais
        // repoussée à Dataverse (LcrDeliverySync ne pousse que PENDING),
        // et même une ligne PENDING est protégée contre les doublons par
        // findExistingDataverseId (filgo_name) avant chaque POST.
        new Thread(() -> {
            try {
                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb lcrDbCheckVide =
                    new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(getApplicationContext());
                int totalActuel;
                try {
                    totalActuel = lcrDbCheckVide.getTotalCount();
                } finally {
                    try { lcrDbCheckVide.close(); } catch (Exception ignored) {}
                }
                if (totalActuel == 0) {
                    android.util.Log.i("RestoreAuto", "table locale vide — restauration automatique depuis les backups JSON");
                    com.pa.lcr.lcp.storage.LocalDeliveryBackup.restoreAllAsync(getApplicationContext(),
                        (restored, skipped, failed, messages) -> {
                            android.util.Log.i("RestoreAuto", "terminé — " + restored + " restaurée(s), "
                                + skipped + " déjà présente(s)/ignorée(s), " + failed + " erreur(s)");
                            if (restored > 0) {
                                com.pa.lcrdemo.dataverse.DeliverySyncScheduler.triggerNow(getApplicationContext());
                            }
                        });
                }
            } catch (Exception eRestoreAuto) {
                android.util.Log.w("RestoreAuto", "vérification table vide ERR (non-bloquant): " + eRestoreAuto.getMessage());
            }
        }, "RestoreAutoStartup").start();

        // ✅ (demande Paul 31 juillet 2026 : "tout persister") — LogBus était jusqu'ici un
        // buffer 100% en mémoire, jamais persisté, invisible pour le RCA après coup. Ce
        // listener écrit chaque événement (UI/API/IO_TX/IO_RX) dans log_bus_event de façon
        // async, sans jamais ralentir l'émission LogBus elle-même.
        // ✅ CORRIGÉ (13 oct 2026, demande Paul — "j'ai en moyenne trois inscriptions
        // avec la même date et heure") — confirmé par le log Support: 1 copie de chaque
        // événement avant la première relance, 2 après la deuxième, 3 après la troisième.
        // Cause: LogBus est statique (survit aux recréations de l'activité dans le même
        // processus) alors que ce listener était recréé à CHAQUE onCreate() sans jamais
        // être retiré — N onCreate() = N listeners = N insertions du même événement dans
        // log_bus_event. Maintenant: UN SEUL listener de persistance pour tout le
        // processus (store basé sur l'Application, aucune fuite d'Activity).
        synchronized (MainActivity.class) {
            if (logBusPersistListener == null) {
                logBusPersistStore = new com.pa.lcr.lcp.storage.LogBusStore(getApplicationContext());
                final com.pa.lcr.lcp.storage.LogBusStore storeUnique = logBusPersistStore;
                logBusPersistListener = event -> storeUnique.addEventAsync(
                        event.node, event.src != null ? event.src.name() : "", event.msg);
                LogBus.addListener(logBusPersistListener);
            }
        }

        // ✅ MSAL — init + login au premier démarrage de l'APK
        // Après ce premier login le token est en cache → silent pour toutes les livraisons
        MsalTokenProvider msal = new MsalTokenProvider(this);
        msal.init(new MsalTokenProvider.InitCallback() {
            @Override
            public void onReady() {
                msal.acquireToken(MainActivity.this, new MsalTokenProvider.TokenCallback() {
                    @Override
                    public void onSuccess(String token) {
                        android.util.Log.i("MSAL", "Token OK — Dataverse prêt");
                        // Déclencher sync immédiat si items en attente
                        DeliverySyncScheduler.triggerNow(MainActivity.this);
                        // ✅ Sync filgo_delivery_status + filgo_note_template au lancement
                        new Thread(() -> {
                            com.pa.lcrdemo.dataverse.LcrDeliverySync.syncAll(
                                MainActivity.this, token);
                            // Formulaires et bannieres d'impression (30 oct 2026) : Dataverse -> tables locales,
                            // puis tables locales -> service d'impression. Jamais d'exception vers l'appelant.
                            com.pa.lcrdemo.dataverse.PrintDataverseSync.syncAll(
                                MainActivity.this, token);
                        }).start();
                    }
                    @Override
                    public void onError(Exception e) {
                        android.util.Log.w("MSAL", "Token ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "MainActivity.Token", e); } catch (Exception ignored) {}
                    }
                });
            }
            @Override
            public void onError(Exception e) {
                android.util.Log.e("MSAL", "Init ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "MainActivity.Init", e); } catch (Exception ignored) {}
            }
        });

        refreshApiStatus();
        logUi(null, "UI prête — Scan USB requis");
        // ✅ Démarrage API via LcrHttpService (foreground service permanent)
        android.content.Intent svcIntent = new android.content.Intent(this, LcrHttpService.class);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            startForegroundService(svcIntent);
        } else {
            startService(svcIntent);
        }
        
        // ✅ CORRIGÉ (2 sept 2026, demande Paul — "tu as un affaire qui
        // hijack l'apk") — trouvé la vraie cause racine : ce commentaire
        // disait "au lancement (APK fermé)", supposant onCreate() une
        // seule fois — mais onCreate() peut être appelée PLUSIEURS fois
        // dans le même processus (recréation d'activité), et rien
        // n'effaçait jamais l'Intent après traitement. getIntent()
        // retournait donc TOUJOURS le même vieux deep link, rejoué à
        // chaque recréation — un vrai auto-hijacking causé par notre
        // propre code, sans aucune intervention réelle de FieldService.
        // Consomme l'Intent ici, une fois traité, pour qu'une future
        // recréation ne le rejoue jamais.
        if (!intentRejoueDepuisHistorique(getIntent(), "onCreate")) {
            deepLinkHandler.handleDeepLink(getIntent());
        }
        setIntent(new android.content.Intent());
    }

    // ✅ AJOUTÉ (13 oct 2026, demande Paul — "si j'entre dans l'apk sans passer
    // par le deeplink pcf, j'ai une nouvelle livraison qui démarre sans l'avoir
    // demandée") — confirmé par log réel: un deep link (avec stopid/productid)
    // arrive à handleDeepLink() au simple retour dans l'APK depuis Field Service
    // (après RETOUR_WO), sans qu'aucun nouveau deep link ne parte du PCF.
    // Quand l'utilisateur revient via les applications récentes, Android relance
    // l'activité avec l'Intent D'ORIGINE de la tâche (le dernier deep link) et
    // pose FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY — l'effacement de l'Intent déjà en
    // place (2 sept) ne couvre pas ce cas, car il n'agit que dans l'instance en
    // cours. Un vrai deep link envoyé par Field Service n'a jamais ce flag.
    // Ne touche à rien d'autre: ping/livraison réels passent comme avant.
    private boolean intentRejoueDepuisHistorique(android.content.Intent in, String origine) {
        try {
            if (in == null || in.getData() == null) return false;
            int flags = in.getFlags();
            if ((flags & android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) {
                String msg = "[DEEP-LINK] ignoré — intent rejoué depuis l'historique (" + origine
                    + ", flags=0x" + Integer.toHexString(flags) + ") — aucune livraison armée";
                android.util.Log.w("MainActivity", msg + " data=" + in.getData());
                try { com.pa.lcr.lcp.log.LogBus.api(0, msg); } catch (Exception ignored) {}
                return true;
            }
            android.util.Log.i("MainActivity", "deep link reçu (" + origine + ", flags=0x" + Integer.toHexString(flags) + ")");
        } catch (Exception e) {
            android.util.Log.w("MainActivity", "intentRejoueDepuisHistorique ERR (non-bloquant): " + e.getMessage());
        }
        return false;
    }

    @Override
    protected void onStart() {
        super.onStart();
        // ✅ AJOUTÉ (11 août 2026) — [DÉBUT-SESSION] lié au [FIN-SESSION]
        // précédent, même principe que CONNEXION/DÉCONNEXION.
        String sourceStart;
        if (lastOnStopTs > 0) {
            long ecouleMs = System.currentTimeMillis() - lastOnStopTs;
            sourceStart = " — après " + (ecouleMs / 1000) + "s en arrière-plan";
        } else {
            sourceStart = " — premier démarrage de cette instance";
        }
        LogBus.ui(0, "[DÉBUT-SESSION] App visible" + sourceStart);
        IntentFilter f = new IntentFilter();
        f.addAction(UsbReceiver.ACTION_USB_READY);
        f.addAction(UsbReceiver.ACTION_USB_DETACHED);
        f.addAction(ACTION_USB_PERMISSION);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        // ✅ AJOUT: signal API -> UI (BT/USB)
        f.addAction(ACTION_NODE_SEEN);
        // Android 9-13 : registerReceiver(receiver, filter) — sans flag
        // Android 14+  : registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        // ✅ FIX CRITIQUE (11 août 2026) — garde contre le double
        // enregistrement si onStart() se déclenche deux fois de suite sans
        // onStop() entre les deux (voir commentaire du champ
        // usbUiReceiverRegistered plus haut).
        if (!usbUiReceiverRegistered) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                registerReceiver(usbUiReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(usbUiReceiver, f);
            }
            usbUiReceiverRegistered = true;
        }

        LogBus.addListener(mainLogListener);

        // ✅ FIX CRITIQUE (5 août 2026, demande Paul — retracé ligne par
        // ligne : "je fais retour au bon de travail, ensuite lancer
        // livraison, aussitôt de retour dans l'apk par deeplink, je vois
        // USB(OFF)... avant on avait pas ce trouble nulle part") — trouvé :
        // ce code voyait que UsbSession gardait encore une référence au port
        // et la réutilisait AVEUGLÉMENT, sans jamais vérifier qu'elle était
        // encore vivante. Entre le clic "retour au bon de travail" et le
        // retour dans l'app via deep link, l'app passe par onStop() (qui
        // désenregistre le receiver USB) pendant que tu es dans FieldService
        // — Android peut légitimement suspendre l'accès USB d'une app en
        // arrière-plan. Au retour, la référence en mémoire existe encore,
        // mais la connexion sous-jacente peut être morte — exactement comme
        // le port périmé qu'on a dû corriger côté api_openPingUsb(). Un
        // débranchement/rebranchement physique force TOUJOURS une vraie
        // réouverture (resetUsbState + scan + open) — c'est pour ça que ça
        // marche systématiquement. Ici : le retour au premier plan fait
        // maintenant la MÊME chose — on ne fait plus confiance à la
        // référence existante, on force une vraie réouverture, à chaque
        // retour, comme un "débranchement/rebranchement logiciel".
        UsbSerialPort p = UsbSession.getPort();
        if (p != null && usbPort == null) {
            android.util.Log.i("MainActivity", "onStart: référence USB existante trouvée — "
                + "vérification/réouverture forcée avant réutilisation (comme un rebranchement)");
            resetUsbState("ONSTART_FORCE_REFRESH");
            ui.post(() -> { scanUsb(); openSelectedUsb(); });
        }
        refreshGlobalLogView();
        // ✅ Rattrapage — sync tabs avec sessions connues (cas arrière-plan)
        ui.postDelayed(this::syncTabsFromActiveSessions, 400);
        // ✅ AJOUTÉ (11 nov 2026, demande Paul — « encore l'écran blanc, on ne sait pas ce qui se passe ») — vérification
        // 4 s après chaque retour au premier plan : on ÉCRIT dans Support l'état réel de l'écran (tabs, tab courant,
        // sessions connues) et on répare ce qui est réparable (tab courant perdu, tabs absents alors qu'une session existe).
        ui.postDelayed(this::verifierEcranNonVide, 4000);
    }

    private void verifierEcranNonVide() {
        try {
            if (isFinishing() || isDestroyed()) return;
            int nbTabs; String courant; String cles;
            synchronized (tabsByKey) { nbTabs = tabsByKey.size(); courant = currentTabKey; cles = tabsByKey.keySet().toString(); }
            List<String[]> known = RegisterSessionManager.get(this).listKnownRegisters();
            int nbSessions = known == null ? 0 : known.size();
            boolean tabCourantValide;
            synchronized (tabsByKey) { tabCourantValide = courant != null && tabsByKey.containsKey(courant); }
            logUi(null, "[ÉCRAN] contrôle 4 s après retour — tabs=" + nbTabs + " " + cles + " tabCourant=" + courant
                + (tabCourantValide ? " (valide)" : " (ABSENT)") + " sessionsConnues=" + nbSessions);
            if (nbTabs > 0 && !tabCourantValide) {
                String premier; synchronized (tabsByKey) { premier = tabsByKey.keySet().iterator().next(); }
                logUi(null, "[ÉCRAN] tab courant perdu — activation de " + premier);
                selectRegisterTabByKey(premier);
                showRegisterFragmentByKey(premier);
            } else if (nbTabs == 0 && nbSessions > 0) {
                logUi(null, "[ÉCRAN] AUCUN tab alors qu'une session existe — resynchronisation");
                syncTabsRetries = 0;
                syncTabsFromActiveSessions();
            }
        } catch (Exception e) {
            logUi(null, "[ÉCRAN] contrôle ERR: " + e.getMessage());
        }
    }

    /**
     * ✅ Rattrapage UI — synchronise les tabs avec les sessions LCP connues.
     * Appelé au retour au premier plan pour rattraper les NODE_SEEN manqués en arrière-plan.
     */
    // ✅ FIX (11 nov 2026, demande Paul — « écran blanc, je dois basculer sur Filgo-Registre puis mode admin pour
    // récupérer l'interface simple ») — preuve BD 11:10:41 et 11:15:48 : Activity recréée, syncTabs ne trouve AUCUN
    // transport confirmé (le registre se reconnecte encore), saute l'entrée, puis le tab provisoire « unknown » est
    // supprimé → plus aucun tab → écran vide jusqu'à un nouveau passage en arrière-plan. Maintenant : on REJOUE la
    // synchronisation tant qu'une session connue n'a pas de transport/tab (toutes les 2 s, 30 s max), on la rejoue
    // aussi à chaque [CONNEXION], et si rien ne revient on lance le diagnostic (écran Support/reconnexion).
    private int syncTabsRetries = 0;
    private static final int SYNC_TABS_RETRIES_MAX = 15;

    /** Appelé quand un registre passe CONNECTED : recrée le tab/écran simplifié s'il manque. */
    public static void resyncTabsApresConnexion() {
        final MainActivity a = ACTIVE_INSTANCE;
        if (a == null) return;
        try { a.ui.post(() -> { a.syncTabsRetries = 0; a.syncTabsFromActiveSessions(); a.prevenirTabsRegistreReconnecte(); }); } catch (Exception ignored) {}
    }

    /** Dit à chaque onglet registre que le registre est revenu : le bouton vert « Lancer la livraison » se réaffiche. */
    private void prevenirTabsRegistreReconnecte() {
        try {
            java.util.List<TabSpec> snapshot;
            synchronized (tabsByKey) { snapshot = new ArrayList<>(tabsByKey.values()); }
            for (TabSpec t : snapshot) {
                Fragment f = getSupportFragmentManager().findFragmentByTag("regtab_" + t.tabKey);
                if (f instanceof RegisterTabFragment) ((RegisterTabFragment) f).surRegistreReconnecte();
            }
        } catch (Exception ignored) {}
    }

    private void syncTabsFromActiveSessions() {
        try {
            RegisterSessionManager sessions = RegisterSessionManager.get(this);
            List<String[]> known = sessions.listKnownRegisters();
            if (known == null || known.isEmpty()) {
                logUi(null, "syncTabs: aucune session connue");
                return;
            }
            boolean manque = false;
            String manqueSerial = ""; int manqueNode = -1;
            logUi(null, "syncTabs: " + known.size() + " session(s) connue(s)");
            boolean focused = false;
            for (String[] reg : known) {
                if (reg == null || reg.length < 3) continue;
                int node;
                try { node = Integer.parseInt(reg[0]); } catch (Exception e) { continue; }
                String serial      = reg[1];
                String transportKey = reg[2];

                if (!isPlausibleSerial(serial)) continue;

                // ✅ FIX (la vraie source du tab TCP fantôme) : avant, si aucun
                // transport n'était encore CONFIRMÉ (pinné) pour ce couple précis
                // (node, serial), le code se repliait sur "le transport actif du
                // moment" — SANS AUCUNE VÉRIFICATION que ce transport ait
                // réellement CE registre. Ça associait à tort un registre
                // "attendu" (ex: le LCR-II du deep link, lié tôt via
                // bindExpectedSerial) au transport actif du moment (ex: le TCP-LC3
                // déjà connecté), créant un onglet fantôme visible ~400ms après
                // chaque retour au premier plan (ex: retour de Field Service).
                // Sans transport CONFIRMÉ, on ne devine plus — on saute cette
                // entrée, la vraie détection (deep link / scan) s'en chargera.
                if (transportKey == null || transportKey.trim().isEmpty()) {
                    logUi(null, "syncTabs: node=" + node + " serial=" + serial
                            + " — aucun transport confirmé, ignoré (pas de devinette)");
                    manque = true; manqueSerial = serial; manqueNode = node;
                    continue;
                }

                String mediaShort = mediaShortFromTransportKey(transportKey);
                String tabKey = tabKeyOf(mediaShort, node, serial);
                boolean exists = tabsByKey.containsKey(tabKey);

                logUi(null, "syncTabs: node=" + node + " serial=" + serial
                        + " media=" + mediaShort + (exists ? " (existant)" : " (nouveau)"));

                // focus sur le premier tab seulement si aucun tab actif
                boolean focus = (!focused && currentTabKey == null);
                upsertRegisterTabFromScan(transportKey, node, 255, serial, focus);
                if (focus) focused = true;

                // Rafraîchir le statut média
                final String fTabKey = tabKeyOf(mediaShortFromTransportKey(transportKey), node, serial);
                ui.postDelayed(() -> refreshOneTabMediaStatus(fTabKey), 100);
            }
            refreshAllTabsMediaStatus();
            if (!manque) {
                syncTabsRetries = 0;
            } else if (syncTabsRetries < SYNC_TABS_RETRIES_MAX) {
                syncTabsRetries++;
                ui.postDelayed(this::syncTabsFromActiveSessions, 2000);
            } else {
                syncTabsRetries = 0;
                boolean aucunTab;
                synchronized (tabsByKey) { aucunTab = tabsByKey.isEmpty(); }
                logUi(null, "syncTabs: registre toujours sans transport après 30 s" + (aucunTab ? " et aucun tab" : "")
                    + " — lancement du diagnostic de reconnexion");
                boolean livraisonActive = false;
                try {
                    for (String[] k : sessions.listKnownRegisters()) {
                        if (k != null && k.length >= 3 && k[2] != null && !k[2].isEmpty() && sessions.hasRunningDeliveryOn(k[2])) livraisonActive = true;
                    }
                } catch (Exception ignoredLa) {}
                // Règle Paul (12 nov 2026) : aucune action automatique sur le lien pendant une livraison.
                if (!livraisonActive && !RegisterConnectionHelper.isDiagnosticEnCours()
                        && !com.pa.lcr.lcp.MultiRegisterApiFacadeImpl.isConnectAutoEnCours()) {
                    final String fSer = manqueSerial; final int fNod = manqueNode;
                    new Thread(() -> new RegisterConnectionHelper(MainActivity.this)
                        .lancerDiagnosticForce("", fNod, fSer, "")).start();
                }
            }
        } catch (Exception e) {
            logUi(null, "syncTabs: erreur: " + e.getMessage());
        }
    }

    @Override
    protected void onStop() {
        // ✅ AJOUTÉ (11 août 2026) — [FIN-SESSION], enregistre l'horodatage
        // pour le lier au prochain [DÉBUT-SESSION].
        lastOnStopTs = System.currentTimeMillis();
        LogBus.ui(0, "[FIN-SESSION] App plus visible (arrière-plan)");
        try { unregisterReceiver(usbUiReceiver); } catch (Exception ignored) {}
        usbUiReceiverRegistered = false;
        LogBus.removeListener(mainLogListener);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (ACTIVE_INSTANCE == this) ACTIVE_INSTANCE = null;
        com.pa.lcr.lcp.MultiRegisterApiFacadeImpl.clearRechercheSuggereeListener(rechercheSuggereeListener);
        stopApiServer("Activity destroyed");
        try { scanExec.shutdownNow(); } catch (Exception ignored) {}
        // ✅ FIX (6 août 2026, demande Paul — balayage systématique des
        // autres classes de bugs, gestion mémoire/cycle de vie) — btExec
        // n'était jamais arrêté ici, contrairement à scanExec juste
        // au-dessus. Si l'Activity est recréée dans le même processus
        // (ex. après finish() suivi d'un relancement rapide), chaque
        // nouvelle instance créait son propre btExec sans jamais nettoyer
        // l'ancien — accumulation de threads au fil des cycles.
        try { btExec.shutdownNow(); } catch (Exception ignored) {}
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(@androidx.annotation.NonNull android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // ✅ Rotation tablette — ne pas recréer les fragments/tabs
        // Le manifest a configChanges="orientation|screenSize|keyboardHidden|screenLayout"
        // donc Android appelle ici au lieu de recréer l'activité
        // Rien à faire — les fragments gèrent leur propre état
        android.util.Log.i("MainActivity",
            "onConfigurationChanged: orientation=" + newConfig.orientation + " — tabs conservés");
    }

    // ✅ Deep Link lcrdemo:// — appelé quand Field Service Mobile lance l'APK
    // Exemples:
    //   lcrdemo://livraison?idWorkOrder=123&serialId=16466294&lcrnode=250
    //   lcrdemo://ping
    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (deepLinkHandler != null && !intentRejoueDepuisHistorique(intent, "onNewIntent")) {
            deepLinkHandler.handleDeepLink(intent);
        }
        // ✅ AJOUTÉ (2 sept 2026, demande Paul — "tu as un affaire qui
        // hijack l'apk") — même correctif que onCreate() : consomme
        // l'Intent une fois traité, pour qu'une recréation ultérieure
        // d'onCreate() ne le rejoue jamais.
        setIntent(new android.content.Intent());
    }



    // ✅ Délégation à DeepLinkHandler
    public void onDeliveryEnded(String woNum, String extraJson) {
        if (deepLinkHandler != null) deepLinkHandler.onDeliveryEnded(woNum, extraJson);
    }

    public void onDeliveryEnded(String woNum, String woIdGuid, String extraJson) {
        if (deepLinkHandler != null) deepLinkHandler.onDeliveryEnded(woNum, woIdGuid, extraJson);
    }

    // ✅ AJOUTÉ (28 août 2026, demande Paul — "les vides ne sont pas
    // supposés l'être... le node, le #série") — relais vers la nouvelle
    // surcharge 5-arg de DeepLinkHandler, avec node/serialId explicites
    // au lieu de laisser DeepLinkHandler retomber sur ses propres champs
    // partagés (currentNode/currentSerialId), jamais mis à jour hors de
    // handleDeepLink().
    public void onDeliveryEnded(String woNum, String woIdGuid, String extraJson,
                                 int node, String serialId) {
        if (deepLinkHandler != null) deepLinkHandler.onDeliveryEnded(woNum, woIdGuid, extraJson, node, serialId);
    }

    // ✅ AJOUTÉ (28 août 2026, demande Paul — "oublie pas d'ajouter
    // toujours le woguid, le bt mac") — relais vers la surcharge 6-arg de
    // DeepLinkHandler, avec mac explicite en plus de node/serialId.
    public void onDeliveryEnded(String woNum, String woIdGuid, String extraJson,
                                 int node, String serialId, String mac) {
        if (deepLinkHandler != null) deepLinkHandler.onDeliveryEnded(woNum, woIdGuid, extraJson, node, serialId, mac);
    }

    // ✅ AJOUTÉ (28 août 2026, demande Paul — "le patch sur le wo est
    // instantané aussi car il permettra au livreur de facturer dans
    // fieldservice") — relais vers patchDataverse() de DeepLinkHandler,
    // pour que le chemin d'annulation (RegisterTabFragment) puisse aussi
    // déclencher le PATCH direct immédiat, jusqu'ici réservé aux
    // livraisons normales.
    public void patchDataverse(String woGuid, String woNum,
                                String net, String gross, String ticket,
                                String status) {
        if (deepLinkHandler != null) deepLinkHandler.patchDataverse(woGuid, woNum, net, gross, ticket, status);
    }

    /**
     * ✅ Délégation à DeepLinkHandler.lancerLivraison() — permet au bouton C
     * (relance manuelle dans l'APK) d'utiliser EXACTEMENT le même chemin que
     * le deep link FieldService: stabilisation BT, oneshot/start, poll de fin,
     * patchDataverse automatique. Seul le ticket number du registre change
     * à chaque appel — woNum/woIdGuid/produit/preset restent ceux du WO en cours.
     */
    /** Retourne le transportKey du tab actif pour un node donné */
    public String getTransportKeyForNode(int node) {
        // ✅ FIX (6 août 2026, concurrence) — itération protégée, voir
        // commentaire sur la déclaration de tabsByKey.
        synchronized (tabsByKey) {
            for (TabSpec t : tabsByKey.values()) {
                if (t.node == node && t.transportKey != null && !t.transportKey.isEmpty())
                    return t.transportKey;
            }
        }
        return null;
    }

    /** Lance la livraison directement via le fragment du tab existant — même chemin que bouton C
     *  Utilisé par DeepLinkHandler quand resolveOrCreateForNode() échoue mais tab existe */
    public boolean lancerLivraisonViaTabExistant(int node, String woNum, String woIdGuid,
            String produit, String presetStr) {
        java.util.List<TabSpec> snapshot;
        synchronized (tabsByKey) { snapshot = new ArrayList<>(tabsByKey.values()); }
        for (TabSpec t : snapshot) {
            if (t.node != node) continue;
            String tabKey = t.tabKey;
            Fragment f = getSupportFragmentManager().findFragmentByTag("regtab_" + tabKey);
            if (!(f instanceof RegisterTabFragment)) continue;
            RegisterTabFragment tab = (RegisterTabFragment) f;
            // Préfiller le WO et lancer comme le bouton C
            tab.prefillFromDeepLink(woNum, woIdGuid, produit, presetStr);
            runOnUiThread(() -> tab.startNewDeliveryCFromDeepLink(woNum, woIdGuid, produit, presetStr));
            android.util.Log.i("MainActivity", "lancerLivraisonViaTabExistant — node=" + node + " wo=" + woNum);
            return true;
        }
        return false;
    }

    public void lancerLivraisonDepuisTab(String transportKey, int node, String serialId,
                                          String woNum, String woIdGuid,
                                          String produit, String presetStr, String mac) {
        if (deepLinkHandler != null) {
            // ✅ FIX : cet appel se faisait DIRECTEMENT sur le thread appelant (le
            // thread UI, puisque déclenché depuis le clic du bouton C). Or
            // lancerLivraison() contient le dialogue "Bon déjà complété", qui affiche
            // via activity.runOnUiThread() PUIS bloque le thread appelant avec
            // latch.await() en attendant le clic. Si le thread appelant EST le thread
            // UI, le dialogue ne peut jamais s'afficher (sa propre file de messages
            // est bloquée) et le clic ne peut jamais arriver — auto-blocage garanti.
            // Partout ailleurs dans le code, cet appel est fait via new Thread(...) —
            // ce point d'entrée était le seul oublié.
            new Thread(() -> deepLinkHandler.lancerLivraisonDepuisNewC(transportKey, node, serialId,
                woNum, woIdGuid, produit, presetStr, mac)).start();
        }
    }
    /**
     * Retourner à Field Service Mobile après la livraison.
     * Construit l'URL ms-dynamicsxrm:// avec le statut et les données
     * que le PCF interceptera pour mettre à jour le SQLite Dataverse local.
     *
     * @param idWorkOrder  GUID de l'ordre de travail (ex: {A4251FF8-...})
     * @param status       "ok", "en_cours", "termine", "erreur"
     * @param extra        données supplémentaires JSON (optionnel, ex: ticketNo, litres)
     */

    private void bindUi() {
        tabLayout = findViewById(R.id.tabLayout);
        pageMain = findViewById(R.id.pageMain);
        pageApiFace = findViewById(R.id.pageApiFace);
        pageConfigure = findViewById(R.id.pageConfigure);
        pageSupport = findViewById(R.id.pageSupport);
        edtSupportTicketFilter = findViewById(R.id.edtSupportTicketFilter);
        edtSupportSerialFilter = findViewById(R.id.edtSupportSerialFilter);
        edtSupportNodeFilter = findViewById(R.id.edtSupportNodeFilter);
        edtSupportKeywordFilter = findViewById(R.id.edtSupportKeywordFilter);
        // ✅ FIX (6 août 2026, demande Paul — "permettre une recherche de
        // type google") — les résultats se rafraîchissent maintenant
        // automatiquement pendant la frappe (avec un court délai pour ne pas
        // relancer une requête à chaque lettre), plus besoin de cliquer
        // "Rafraîchir" après chaque changement.
        android.text.TextWatcher supportLiveSearchWatcher = new android.text.TextWatcher() {
            private final Runnable debounced = () -> refreshSupportEvents();
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                ui.removeCallbacks(debounced);
                ui.postDelayed(debounced, 400);
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        };
        if (edtSupportTicketFilter != null) edtSupportTicketFilter.addTextChangedListener(supportLiveSearchWatcher);
        if (edtSupportSerialFilter != null) edtSupportSerialFilter.addTextChangedListener(supportLiveSearchWatcher);
        if (edtSupportNodeFilter != null) edtSupportNodeFilter.addTextChangedListener(supportLiveSearchWatcher);
        if (edtSupportKeywordFilter != null) edtSupportKeywordFilter.addTextChangedListener(supportLiveSearchWatcher);
        txtSupportCount = findViewById(R.id.txtSupportCount);
        txtSupportNote = findViewById(R.id.txtSupportNote);
        chkSupportErrorsOnly = findViewById(R.id.chkSupportErrorsOnly);
        if (chkSupportErrorsOnly != null) {
            chkSupportErrorsOnly.setOnCheckedChangeListener((btn, checked) -> refreshSupportEvents());
        }
        spnSupportLevelFilter = findViewById(R.id.spnSupportLevelFilter);
        if (spnSupportLevelFilter != null) {
            String[] niveaux = {"Tous les niveaux", "ERROR", "WARN", "CONNECT", "DISCONNECT", "TEST", "INFO"};
            ArrayAdapter<String> adapterNiveaux = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, niveaux);
            adapterNiveaux.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            spnSupportLevelFilter.setAdapter(adapterNiveaux);
            spnSupportLevelFilter.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                    refreshSupportEvents();
                }
                @Override public void onNothingSelected(android.widget.AdapterView<?> parent) {}
            });
        }
        CheckBox chkSupportSelectionMode = findViewById(R.id.chkSupportSelectionMode);
        if (chkSupportSelectionMode != null) {
            chkSupportSelectionMode.setOnCheckedChangeListener((btn, checked) -> {
                supportSelectionMode = checked;
                if (!checked) supportSelectedPositions.clear();
                if (listSupportEvents != null && listSupportEvents.getAdapter() != null) {
                    ((SupportEventAdapter) listSupportEvents.getAdapter()).notifyDataSetChanged();
                }
            });
        }
        txtSupportDiagnosis = findViewById(R.id.txtSupportDiagnosis);
        listSupportEvents = findViewById(R.id.listSupportEvents);
        Button btnSupportRefresh = findViewById(R.id.btnSupportRefresh);
        if (btnSupportRefresh != null) {
            btnSupportRefresh.setOnClickListener(v -> refreshSupportEvents());
        }
        Button btnSupportDiagnose = findViewById(R.id.btnSupportDiagnose);
        if (btnSupportDiagnose != null) {
            btnSupportDiagnose.setOnClickListener(v -> runSupportDiagnosis());
        }
        Button btnSupportCoherence = findViewById(R.id.btnSupportCoherence);
        if (btnSupportCoherence != null) {
            btnSupportCoherence.setOnClickListener(v -> runCoherenceCheck());
        }
        Button btnSupportLexique = findViewById(R.id.btnSupportLexique);
        if (btnSupportLexique != null) {
            btnSupportLexique.setOnClickListener(v -> showSupportLexiqueDialog());
        }
        txtSupportRestoreStatus = findViewById(R.id.txtSupportRestoreStatus);
        Button btnSupportRestoreBackup = findViewById(R.id.btnSupportRestoreBackup);
        if (btnSupportRestoreBackup != null) {
            btnSupportRestoreBackup.setOnClickListener(v -> confirmAndRunRestoreBackup());
        }

        Button btnSupportCopyAll = findViewById(R.id.btnSupportCopyAll);
        if (btnSupportCopyAll != null) {
            btnSupportCopyAll.setOnClickListener(v -> copySupportListToClipboard());
        }
        // ✅ AJOUTÉ (7 août 2026, demande Paul — "un bouton pour vider l'écran
        // support et repartir en neuf, mais avant il doit faire un backup") —
        // confirmation explicite avant l'action (destructive, même avec backup).
        Button btnSupportClearAll = findViewById(R.id.btnSupportClearAll);
        if (btnSupportClearAll != null) {
            btnSupportClearAll.setOnClickListener(v -> {
                new android.app.AlertDialog.Builder(this)
                    .setTitle("Vider l'écran Support")
                    .setMessage("Une copie complète de la base de données sera d'abord sauvegardée "
                        + "(Téléchargements, fichier .db restaurable, conservé 7 jours), puis les "
                        + "événements de l'écran Support seront vidés. Continuer?")
                    .setPositiveButton("Vider", (dlg, which) -> {
                        // ✅ FIX (7 août 2026, demande Paul — "qu'est-ce que tu
                        // prends en backup, il y a deux BD") — trouvé : le
                        // backup ne prenait QUE lcr_delivery.db, jamais
                        // filgo_delivery_status.db (les vraies données de
                        // livraison — ticket_no, net_l, gross_l, sync_status).
                        // Corrigé : les DEUX sont maintenant sauvegardées,
                        // même timestamp partagé pour les regrouper facilement,
                        // même mécanisme déjà éprouvé que le bouton "Backup DB
                        // (Downloads)" existant (backupRawDbToDownloadsQ/
                        // Legacy). Le vidage de log_bus_event n'a lieu
                        // qu'après le succès des DEUX sauvegardes.
                        final String stamp = String.valueOf(System.currentTimeMillis());
                        final String lcrBackupName = "filgo_support_backup_lcr_" + com.pa.lcr.lcp.storage.NomBd.etiquette(MainActivity.this) + "_" + stamp + ".db";
                        final String statusBackupName = "filgo_support_backup_status_" + com.pa.lcr.lcp.storage.NomBd.etiquette(MainActivity.this) + "_" + stamp + ".db";
                        final boolean[] lcrOk = {false};
                        final boolean[] statusOk = {false};
                        final String[] statusDetail = {""};

                        Runnable proceedIfBothDone = () -> {
                            if (!lcrOk[0] || !statusOk[0]) return; // attend les deux
                            com.pa.lcr.lcp.storage.DeliveryLogStore store =
                                new com.pa.lcr.lcp.storage.DeliveryLogStore(getApplicationContext());
                            store.clearLogBusEventOnlyAsync((success, rowsCleared, errorMessage) -> runOnUiThread(() -> {
                                if (success) {
                                    Toast.makeText(this, "Backup complet (2 BD) effectué, "
                                        + rowsCleared + " événements vidés — écran Support réinitialisé", Toast.LENGTH_LONG).show();
                                    refreshSupportEvents();
                                } else {
                                    Toast.makeText(this, "Backup OK mais échec du vidage : " + errorMessage, Toast.LENGTH_LONG).show();
                                }
                            }));
                        };

                        com.pa.lcr.lcp.storage.DeliveryLogStore storeForBackup =
                            new com.pa.lcr.lcp.storage.DeliveryLogStore(getApplicationContext());
                        storeForBackup.backupDbToDownloadsAsync(getApplicationContext(), lcrBackupName, (ok1, name1, detail1) -> {
                            lcrOk[0] = ok1;
                            if (!ok1) {
                                runOnUiThread(() -> Toast.makeText(this,
                                    "Échec backup lcr_delivery.db — écran NON vidé : " + detail1, Toast.LENGTH_LONG).show());
                                return;
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                backupRawDbToDownloadsQ(LcrDeliveryStatusDb.DB_NAME, statusBackupName, (ok2, name2, detail2) -> {
                                    statusOk[0] = ok2;
                                    statusDetail[0] = detail2;
                                    if (!ok2) {
                                        runOnUiThread(() -> Toast.makeText(this,
                                            "Échec backup filgo_delivery_status.db — écran NON vidé : " + detail2, Toast.LENGTH_LONG).show());
                                        return;
                                    }
                                    proceedIfBothDone.run();
                                });
                            } else {
                                backupRawDbToDownloadsLegacy(LcrDeliveryStatusDb.DB_NAME, statusBackupName, (ok2, name2, detail2) -> {
                                    statusOk[0] = ok2;
                                    statusDetail[0] = detail2;
                                    if (!ok2) {
                                        runOnUiThread(() -> Toast.makeText(this,
                                            "Échec backup filgo_delivery_status.db — écran NON vidé : " + detail2, Toast.LENGTH_LONG).show());
                                        return;
                                    }
                                    proceedIfBothDone.run();
                                });
                            }
                        });
                    })
                    .setNegativeButton("Annuler", null)
                    .show();
            });
        }
        // ✅ AJOUTÉ (7 août 2026, demande Paul — "oui" à l'ajout d'une vraie
        // restauration) — liste les backups disponibles (les plus récents en
        // premier), choix explicite, confirmation, puis restauration +
        // redémarrage forcé (nécessaire pour repartir sur une connexion
        // SQLite propre après avoir remplacé le fichier .db vivant).
        Button btnSupportRestore = findViewById(R.id.btnSupportRestore);
        if (btnSupportRestore != null) {
            btnSupportRestore.setOnClickListener(v -> {
                com.pa.lcr.lcp.storage.DeliveryLogStore.listSupportBackupsAsync(getApplicationContext(), backups -> runOnUiThread(() -> {
                    // ✅ MODIFIÉ (19 oct 2026, demande Paul — "je veux pouvoir importer la BD dans l'apk") —
                    // la liste MediaStore ne montre que les fichiers créés par l'app elle-même : un
                    // .db copié à la main dans Téléchargements n'y apparaît pas. Premier choix =
                    // sélecteur de fichiers Android (n'importe quel .db), puis les backups listés.
                    String[] labels = new String[backups.size() + 1];
                    labels[0] = "\uD83D\uDCC2  Choisir un fichier .db\u2026";
                    for (int i = 0; i < backups.size(); i++) {
                        com.pa.lcr.lcp.storage.DeliveryLogStore.BackupInfo b = backups.get(i);
                        String dateStr = android.text.format.DateFormat.format("yyyy-MM-dd HH:mm:ss", b.dateAddedMs).toString();
                        labels[i + 1] = dateStr + "  \u2014  " + b.displayLabel;
                    }
                    new android.app.AlertDialog.Builder(this)
                        .setTitle("Restaurer depuis un backup")
                        .setItems(labels, (dlg, which) -> {
                            if (which == 0) {
                                ouvrirSelecteurRestaurationDb();
                                return;
                            }
                            confirmerEtRestaurerBackup(backups.get(which - 1));
                        })
                        .setNegativeButton("Annuler", null)
                        .show();
                }));
            });
        }
        edtSupportValidatedBy = findViewById(R.id.edtSupportValidatedBy);
        rowSupportIncident = findViewById(R.id.rowSupportIncident);
        Button btnSupportRecordIncident = findViewById(R.id.btnSupportRecordIncident);
        if (btnSupportRecordIncident != null) {
            btnSupportRecordIncident.setOnClickListener(v -> recordSupportIncidents());
        }

        btnScanUsb = findViewById(R.id.btnScanUsb);
        btnPingUsb = findViewById(R.id.btnPingUsb);
        btnQuit = findViewById(R.id.btnQuit);
        spnUsbDevices = findViewById(R.id.spnUsbDevices);
txtActiveNode = findViewById(R.id.txtActiveNode);
tabRegisters = findViewById(R.id.tabRegisters);
        registerContainer = findViewById(R.id.registerContainer);

        cbShowLog = findViewById(R.id.cbShowLog);
        logPanel = findViewById(R.id.logPanel);
        txtLog = findViewById(R.id.txtLog);
        logScroll = findViewById(R.id.logScroll);
        btnClearLog = findViewById(R.id.btnClearLog);
        btnCopyLog = findViewById(R.id.btnCopyLog);
        btnScrollDown = findViewById(R.id.btnScrollDown);
        cbTxRx = findViewById(R.id.cbTxRx);
        cbLogTs = findViewById(R.id.cbLogTs);

        txtApiStatus = findViewById(R.id.txtApiStatus);
        txtApiUrl = findViewById(R.id.txtApiUrl);
        btnApiStart = findViewById(R.id.btnApiStart);
        btnApiStop = findViewById(R.id.btnApiStop);
        btnDbBackup = findViewById(R.id.btnDbBackup);

        // CONFIGURE status + BT
        txtMediaActive = findViewById(R.id.txtMediaActive);
        txtNodesActive = findViewById(R.id.txtNodesActive);
        spnBtBonded = findViewById(R.id.spnBtBonded);
        btnBtRefresh = findViewById(R.id.btnBtRefresh);
        btnBtConnect = findViewById(R.id.btnBtConnect);
        btnBtDisconnect = findViewById(R.id.btnBtDisconnect);
        txtBtStatus = findViewById(R.id.txtBtStatus);
       
        // ✅ BT Signal
        btnBtSignalScan = findViewById(R.id.btnBtSignalScan);
        txtBtSignalResult = findViewById(R.id.txtBtSignalResult);   

        // CONFIGURE: scan registres (par média)
        btnScanUsbRegs = findViewById(R.id.btnScanUsbRegs);
        txtUsbRegsFound = findViewById(R.id.txtUsbRegsFound);
        btnScanBtRegs = findViewById(R.id.btnScanBtRegs);
        txtBtRegsFound = findViewById(R.id.txtBtRegsFound);
        btnScanWifiRegs = findViewById(R.id.btnScanWifiRegs);
        txtWifiRegsFound = findViewById(R.id.txtWifiRegsFound);
        containerKnownTcp = findViewById(R.id.containerKnownTcp);
        edtTcpNode = findViewById(R.id.edtTcpNode);
        edtTcpOctet1 = findViewById(R.id.edtTcpOctet1);
        edtTcpOctet2 = findViewById(R.id.edtTcpOctet2);
        edtTcpOctet3 = findViewById(R.id.edtTcpOctet3);
        edtTcpOctet4 = findViewById(R.id.edtTcpOctet4);
        txtTcpSubnetDetected = findViewById(R.id.txtTcpSubnetDetected);
        edtTcpPort = findViewById(R.id.edtTcpPort);
        btnTcpConnect = findViewById(R.id.btnTcpConnect);
        txtTcpStatus = findViewById(R.id.txtTcpStatus);

        // CONFIGURE: Ajout manuel (2 registres / média)
        edtUsbNode1 = findViewById(R.id.edtUsbNode1);
        edtUsbNode2 = findViewById(R.id.edtUsbNode2);
        txtUsbSerial1 = findViewById(R.id.txtUsbSerial1);
        txtUsbSerial2 = findViewById(R.id.txtUsbSerial2);
        btnUsbConnect1 = findViewById(R.id.btnUsbConnect1);
        btnUsbConnect2 = findViewById(R.id.btnUsbConnect2);

        edtBtNode1 = findViewById(R.id.edtBtNode1);
        edtBtNode2 = findViewById(R.id.edtBtNode2);
        txtBtSerial1 = findViewById(R.id.txtBtSerial1);
        txtBtSerial2 = findViewById(R.id.txtBtSerial2);
        btnBtConnect1 = findViewById(R.id.btnBtConnect1);
        btnBtConnect2 = findViewById(R.id.btnBtConnect2);
        // ✅ Valeur initiale posée ici ; refreshApiStatus() (appelée dans
        // onCreate()) écrase ensuite avec l'état réel de LcrHttpService.
        if (txtApiUrl != null) {
            txtApiUrl.setText("https://127.0.0.1:" + LcrHttpService.getApiPort());
        }
    }

    private void initUiDefaults() {
        if (txtActiveNode != null) txtActiveNode.setText("Node actif : —");
        if (cbShowLog != null) cbShowLog.setChecked(false);
        if (logPanel != null) logPanel.setVisibility(View.GONE);

        SharedPreferences prefs = getSharedPreferences("prefs", MODE_PRIVATE);
        boolean showTxRx = prefs.getBoolean("log_tx_rx", false);
        if (cbTxRx != null) cbTxRx.setChecked(showTxRx);
        LogBus.SHOW_IO = showTxRx;

        boolean ts = prefs.getBoolean("log_ts", false);
        logTsEnabled = ts;
        if (cbLogTs != null) cbLogTs.setChecked(ts);
        LogBus.SHOW_TS = ts;
    nodeItems.clear();
        // ⚠️ RETOUR EN ARRIÈRE : le retrait de cet appel a cassé la création
        // de TOUS les onglets (pas seulement le placeholder). Remis en place
        // le temps de comprendre la vraie dépendance avant de retoucher.
        ensureRegisterTab(250, 255, true);

        mainLogViewSinceMs = 0L;
        refreshGlobalLogView();
    }

    private void wireUi() {
        if (btnScanUsb != null) btnScanUsb.setOnClickListener(v -> {
            // ✅ FIX (7 août 2026, demande Paul — coupe-circuit) — clic
            // manuel depuis Configure réarme le coupe-circuit.
            if (autoReconnectCircuitBroken) {
                autoReconnectCircuitBroken = false;
                autoReconnectStreakCount = 0;
                logUi(null, "Coupe-circuit réarmé (action manuelle depuis Configure)");
            }
            scanUsb();
        });
        if (btnPingUsb != null) btnPingUsb.setOnClickListener(v -> openSelectedUsb());
        if (btnQuit != null) btnQuit.setOnClickListener(v -> confirmQuit());
        // Appui long sur le bouton power : redémarrer l'application (appui court = quitter, inchangé).
        if (btnQuit != null) btnQuit.setOnLongClickListener(v -> { confirmRestart(); return true; });

        // Tabs registres
        if (tabRegisters != null) {
            tabRegisters.addOnTabSelectedListener(new TabLayout.OnTabSelectedListener() {
                @Override public void onTabSelected(TabLayout.Tab tab) {
                    Object tag = (tab != null) ? tab.getTag() : null;
                    if (tag instanceof String) showRegisterFragmentByKey((String) tag);
                }
                @Override public void onTabUnselected(TabLayout.Tab tab) {}
                @Override public void onTabReselected(TabLayout.Tab tab) {
                    Object tag = (tab != null) ? tab.getTag() : null;
                    if (tag instanceof String) showRegisterFragmentByKey((String) tag);
                }
            });

            // Long press → dialogue Reconnect / Supprimer
            tabRegisters.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) ->
                attachTabLongPressListeners());
        }

        // Log global
        if (cbShowLog != null) {
            cbShowLog.setOnCheckedChangeListener((buttonView, checked) -> {
                if (logPanel != null) logPanel.setVisibility(checked ? View.VISIBLE : View.GONE);
                logUi(null, "Option Afficher log global: " + (checked ? "ON" : "OFF"));
                if (checked) refreshGlobalLogView();
            });
        }
        if (btnClearLog != null) {
            btnClearLog.setOnClickListener(v -> {
                mainLogViewSinceMs = System.currentTimeMillis();
                if (txtLog != null) txtLog.setText("");
                logUi(null, "Clear log (vue MAIN)");
            });
        }
        if (btnCopyLog != null) {
            btnCopyLog.setOnClickListener(v -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("log", txtLog != null ? txtLog.getText() : ""));
                logUi(null, "Log copié dans le presse-papiers");
            });
        }
        if (btnScrollDown != null) {
            btnScrollDown.setOnClickListener(v -> {
                if (logScroll != null) logScroll.fullScroll(View.FOCUS_DOWN);
            });
        }
        if (cbTxRx != null) {
            cbTxRx.setOnCheckedChangeListener((buttonView, checked) -> {
                SharedPreferences prefs = getSharedPreferences("prefs", MODE_PRIVATE);
                prefs.edit().putBoolean("log_tx_rx", checked).apply();
                LogBus.SHOW_IO = checked;
                logUi(null, "Option TX/RX (vue MAIN): " + (checked ? "ON" : "OFF"));
                refreshGlobalLogView();
            });
        }
        if (cbLogTs != null) {
            cbLogTs.setOnCheckedChangeListener((buttonView, checked) -> {
                SharedPreferences prefs = getSharedPreferences("prefs", MODE_PRIVATE);
                prefs.edit().putBoolean("log_ts", checked).apply();
                logTsEnabled = checked;
                LogBus.SHOW_TS = checked;
                logUi(null, "Option timestamps (UI+IO+API): " + (checked ? "ON" : "OFF"));
                refreshGlobalLogView();
            });
        }

        // API-Face
        if (btnApiStart != null) btnApiStart.setOnClickListener(v -> startApiServer());
        if (btnApiStop != null) btnApiStop.setOnClickListener(v -> stopApiServer("Stop button"));

        if (btnDbBackup != null) {
            btnDbBackup.setOnClickListener(v -> doBackupDb());
            btnDbBackup.setOnLongClickListener(v -> { requestBackupDir(); return true; });
        }

        // ✅ (retiré 3 août 2026, demande Paul : "la partie Field Service Mobile je
        // supprimerais cette notion là") — carte et wiring Field Service Mobile
        // entièrement retirés de l'onglet API (anciennement API-Face).

        // BT
        if (btnBtRefresh != null) btnBtRefresh.setOnClickListener(v -> refreshBondedBtList());
        if (btnBtConnect != null) btnBtConnect.setOnClickListener(v -> btConnectSelected());
        // ✅ AJOUTÉ (10 août 2026, demande Paul — "candidats à valider...
        // capable d'annuler... sans briser l'apk") — lecture seule, aucun
        // effet sur l'état de connexion réel de l'app.
        // ✅ AJOUTÉ (20 août 2026, demande Paul — "le scroll... pas facile à
        // gérer") — un ScrollView imbriqué dans un autre ScrollView cause
        // un conflit de gestes classique sur Android : le ScrollView
        // externe (celui de tout l'onglet Configure) capte le geste avant
        // que celui-ci, plus petit, ne puisse défiler son propre contenu.
        // Correctif standard : demander explicitement au parent de ne pas
        // intercepter le geste tant que le doigt touche à l'intérieur de
        // CE ScrollView précis.
        android.widget.ScrollView scrollValiderCandidatsResult = findViewById(R.id.scrollValiderCandidatsResult);
        if (scrollValiderCandidatsResult != null) {
            scrollValiderCandidatsResult.setOnTouchListener((v, event) -> {
                v.getParent().requestDisallowInterceptTouchEvent(true);
                return false;
            });
        }
        Button btnValiderCandidats = findViewById(R.id.btnValiderCandidats);
        Button btnAnnulerCandidats = findViewById(R.id.btnAnnulerCandidats);
        TextView txtValiderCandidatsResult = findViewById(R.id.txtValiderCandidatsResult);
        if (btnAnnulerCandidats != null) btnAnnulerCandidats.setVisibility(View.GONE);
        if (txtValiderCandidatsResult != null) txtValiderCandidatsResult.setVisibility(View.GONE);
        if (scrollValiderCandidatsResult != null) scrollValiderCandidatsResult.setVisibility(View.GONE);
        // ✅ REMPLACÉ (9 sept 2026, demande Paul — "on utilise le bouton
        // démarrer la validation on remplace tout ça") — ouvre maintenant
        // RegisterValidationActivity (écran plein écran, cases à cocher
        // par candidat) au lieu de validerCandidats() directement dans ce
        // scroll. validerCandidats() elle-même reste inchangée dans le
        // fichier (au cas où), simplement plus jamais appelée depuis ici.
        if (btnValiderCandidats != null) {
            btnValiderCandidats.setOnClickListener(v ->
                startActivity(new android.content.Intent(MainActivity.this, RegisterValidationActivity.class)));
        }
        // 3 nov 2026 (demande Paul) — Configurer → Changer le node du registre (champ LCP 102).
        Button btnChangerNode = findViewById(R.id.btnChangerNode);
        if (btnChangerNode != null) {
            btnChangerNode.setOnClickListener(v -> {
                TabSpec sp = currentTabKey != null ? tabsByKey.get(currentTabKey) : null;
                if (sp == null || sp.serialId == null || sp.serialId.trim().isEmpty()
                        || sp.transportKey == null || sp.transportKey.trim().isEmpty()) {
                    Toast.makeText(MainActivity.this,
                        "Ouvre d'abord l'onglet du registre (connecté, avec son #série).", Toast.LENGTH_LONG).show();
                    return;
                }
                android.content.Intent it = new android.content.Intent(MainActivity.this, RegisterNodeActivity.class);
                it.putExtra("serial", sp.serialId.trim());
                it.putExtra("node", sp.node);
                it.putExtra("transportKey", sp.transportKey.trim());
                it.putExtra("isLc3", sp.isLc3);
                startActivity(it);
            });
        }
        // 4 nov 2026 (demande Paul) — Configurer : console registre (lecture seule) + connexion directe repliée par défaut.
        Button btnConsoleRegistre = findViewById(R.id.btnConsoleRegistre);
        if (btnConsoleRegistre != null) {
            btnConsoleRegistre.setOnClickListener(v -> {
                // 4 nov 2026 (demande Paul) : la console propose TOUS les registres des onglets ouverts (2 ou 3), pas
                // seulement l'onglet actif ; l'onglet actif est présélectionné.
                java.util.ArrayList<String> serials = new java.util.ArrayList<>();
                java.util.ArrayList<String> transports = new java.util.ArrayList<>();
                java.util.ArrayList<Integer> nodes = new java.util.ArrayList<>();
                java.util.ArrayList<Boolean> lc3s = new java.util.ArrayList<>();
                int selected = 0;
                synchronized (tabsByKey) {
                    for (java.util.Map.Entry<String, TabSpec> e : tabsByKey.entrySet()) {
                        TabSpec sp = e.getValue();
                        if (sp == null || sp.serialId == null || sp.serialId.trim().isEmpty()
                                || sp.transportKey == null || sp.transportKey.trim().isEmpty()) continue;
                        if (e.getKey() != null && e.getKey().equals(currentTabKey)) selected = serials.size();
                        serials.add(sp.serialId.trim());
                        transports.add(sp.transportKey.trim());
                        nodes.add(sp.node);
                        lc3s.add(sp.isLc3);
                    }
                }
                if (serials.isEmpty()) {
                    Toast.makeText(MainActivity.this,
                        "Aucun registre connecté (avec son #série) dans les onglets.", Toast.LENGTH_LONG).show();
                    return;
                }
                int[] nodeArr = new int[nodes.size()];
                boolean[] lc3Arr = new boolean[lc3s.size()];
                for (int i = 0; i < nodeArr.length; i++) { nodeArr[i] = nodes.get(i); lc3Arr[i] = lc3s.get(i); }
                android.content.Intent it = new android.content.Intent(MainActivity.this, RegisterConsoleActivity.class);
                it.putExtra("serials", serials.toArray(new String[0]));
                it.putExtra("transports", transports.toArray(new String[0]));
                it.putExtra("nodes", nodeArr);
                it.putExtra("lc3s", lc3Arr);
                it.putExtra("selected", selected);
                startActivity(it);
            });
        }
        final Button btnToggleConnexion = findViewById(R.id.btnToggleConnexionDirecte);
        final android.view.View containerConnexion = findViewById(R.id.containerConnexionDirecte);
        if (btnToggleConnexion != null && containerConnexion != null) {
            btnToggleConnexion.setOnClickListener(v -> {
                boolean ouvrir = containerConnexion.getVisibility() != android.view.View.VISIBLE;
                containerConnexion.setVisibility(ouvrir ? android.view.View.VISIBLE : android.view.View.GONE);
                btnToggleConnexion.setText((ouvrir ? "▾" : "▸") + " Connexion directe (USB / Bluetooth / TCP)");
            });
        }
        // 29 oct 2026 (demande Paul) — Configurer → Imprimantes (ajout pilote + BT-MAC + citerne).
        Button btnConfigImprimantes = findViewById(R.id.btnConfigImprimantes);
        if (btnConfigImprimantes != null) {
            btnConfigImprimantes.setOnClickListener(v -> {
                android.content.Intent it = new android.content.Intent(MainActivity.this,
                    com.pa.lcrdemo.print.PrinterConfigActivity.class);
                // Le registre est déjà connu par l'onglet actif : on le passe tel quel.
                TabSpec specActif = currentTabKey != null ? tabsByKey.get(currentTabKey) : null;
                if (specActif != null && specActif.serialId != null && !specActif.serialId.trim().isEmpty()) {
                    it.putExtra("serial", specActif.serialId.trim());
                    it.putExtra("node", specActif.node);
                }
                startActivity(it);
            });
        }
        if (btnAnnulerCandidats != null) {
            btnAnnulerCandidats.setOnClickListener(v -> {
                candidatsAnnules = true;
                logMedia1("[VALIDATION-CANDIDATS] Annulé par l'utilisateur");
            });
        }

        // ✅ RETIRÉ (20 août 2026, demande Paul — section "Forcer la
        // vitesse" séparée retirée, remplacée par l'ajustement par
        // registre détecté, directement dans "Démarrer la validation".
        // Voir ouvrirFenetreChangementDebit() plus bas, appelée depuis
        // ajouterLigneCandidatCliquable()). forcerVitesseRegistre() reste
        // utilisée, mais appelée depuis là maintenant, pas d'ici.
        // ✅ RETIRÉ (20 août 2026, demande Paul — "la section détecter la
        // vitesse n'est plus utile") — bouton séparé retiré, la détection
        // vit maintenant dans validerUnCandidatLectureSeule() (intégrée à
        // "Démarrer la validation").
        if (btnBtDisconnect != null) btnBtDisconnect.setOnClickListener(v -> btDisconnect());
        // ✅ BT Signal scan
        if (btnBtSignalScan != null) {
            btnBtSignalScan.setOnClickListener(v -> {
                if (!ensureLocationPermissionForBtScan(true)) {
                    if (txtBtSignalResult != null)
                        txtBtSignalResult.setText("Permission localisation requise pour le scan RSSI");
                    // ✅ AJOUTÉ (19 oct 2026, demande Paul) — trace dans le journal du support
                    try { com.pa.lcr.lcp.log.LogBus.api(0, "[BT-RSSI] scan non lancé — permission localisation/BLUETOOTH_SCAN requise (mac=" + lastBtMac + ")"); } catch (Exception ignoredLog) {}
                    return;
                }
                if (txtBtSignalResult != null) txtBtSignalResult.setText("Scan RSSI en cours...");
                btnBtSignalScan.setEnabled(false);
                scanExec.execute(() -> {
                    try {
                        MultiRegisterApiFacadeImpl facade = new MultiRegisterApiFacadeImpl(MainActivity.this);
                        com.pa.lcr.lcp.ApiResult r = facade.api_btSignalScan(lastBtMac);
                        String txt;
                        if (r != null && r.code == 1) {
                            JSONObject d = r.data;
                            JSONArray scanned = (d != null) ? d.optJSONArray("scanned") : null;
                            StringBuilder sb = new StringBuilder();
                            sb.append("Scan RSSI — ").append(r.msg).append("\n");
                            if (scanned != null) {
                                for (int i = 0; i < scanned.length(); i++) {
                                    JSONObject row = scanned.optJSONObject(i);
                                    if (row == null) continue;
                                    // ✅ 19 nov 2026 — pas de « -999 dBm (INCONNU) » trompeur : « non mesuré » + qualité réelle de la liaison
                                    int rssiRow = row.optInt("rssi", -999);
                                    boolean rssiOk = rssiRow > -999 && !"INCONNU".equals(row.optString("rssi_quality", "INCONNU"));
                                    sb.append("• ").append(row.optString("name", "?"))
                                      .append("  MAC=").append(row.optString("mac", "?")).append("\n    ");
                                    if (rssiOk) sb.append("Signal : ").append(rssiRow).append(" dBm (").append(row.optString("rssi_quality", "?")).append(")");
                                    else sb.append("Signal radio : non mesuré");
                                    if (row.has("io_quality")) {
                                        sb.append("\n    Liaison avec le registre : ").append(row.optString("io_quality", "?"))
                                          .append("  — latence ").append(row.optInt("io_latency_ms", 0)).append(" ms, ")
                                          .append(row.optInt("io_errors", 0)).append(" erreur(s) / ").append(row.optInt("io_samples", 0)).append(" échanges");
                                    }
                                    sb.append("\n");
                                }
                            }
                            txt = sb.toString().trim();
                            // ✅ AJOUTÉ (19 oct 2026, demande Paul — « sinon il faut l'avoir dans le
                            // log du support ») — le résultat du scan RSSI n'allait qu'à l'écran :
                            // une ligne par appareil trouvé, dans le journal du support.
                            try {
                                int nbScan = (scanned != null) ? scanned.length() : 0;
                                if (nbScan == 0) {
                                    com.pa.lcr.lcp.log.LogBus.api(0, "[BT-RSSI] scan terminé — aucun appareil trouvé (mac visée=" + lastBtMac + ") — " + r.msg);
                                }
                                for (int i = 0; i < nbScan; i++) {
                                    JSONObject rowLog = scanned.optJSONObject(i);
                                    if (rowLog == null) continue;
                                    com.pa.lcr.lcp.log.LogBus.api(0, "[BT-RSSI] mac=" + rowLog.optString("mac", "?")
                                        + " nom=" + rowLog.optString("name", "?")
                                        + " rssi=" + rowLog.optInt("rssi", 0) + " dBm ("
                                        + rowLog.optString("rssi_quality", "?") + ")");
                                }
                            } catch (Exception ignoredLog) {}
                        } else {
                            txt = "Scan RSSI: " + (r != null ? r.msg : "null");
                            try {
                                com.pa.lcr.lcp.log.LogBus.api(0, "[BT-RSSI] scan sans résultat — " + (r != null ? r.msg : "null")
                                    + (r != null && r.data != null ? " " + r.data.toString() : ""));
                            } catch (Exception ignoredLog) {}
                        }
                        final String fTxt = txt;
                        ui.post(() -> {
                            if (txtBtSignalResult != null) txtBtSignalResult.setText(fTxt);
                            btnBtSignalScan.setEnabled(true);
                        });
                    } catch (Exception e) {
                        ui.post(() -> {
                            try { com.pa.lcr.lcp.log.LogBus.api(0, "[BT-RSSI] scan ERR — " + safeMsg(e)); } catch (Exception ignoredLog) {}
                            if (txtBtSignalResult != null) txtBtSignalResult.setText("Scan RSSI ERR: " + safeMsg(e));
                            btnBtSignalScan.setEnabled(true);
                        });
                    }
                });
            });
        }
        

        // CONFIGURE: scan registres par média
        if (btnScanUsbRegs != null) btnScanUsbRegs.setOnClickListener(v -> scanRegistersUsbOnly());
        if (btnScanBtRegs != null) btnScanBtRegs.setOnClickListener(v -> scanRegistersBtOnly());
        if (btnScanWifiRegs != null) btnScanWifiRegs.setOnClickListener(v -> scanWifiRegisters());
        if (btnTcpConnect != null) btnTcpConnect.setOnClickListener(v -> connectTcpManual());

        // CONFIGURE: ajout manuel (2 slots / média)
        if (btnUsbConnect1 != null) btnUsbConnect1.setOnClickListener(v -> connectManualUsbSlot(1));
        if (btnUsbConnect2 != null) btnUsbConnect2.setOnClickListener(v -> connectManualUsbSlot(2));
        if (btnBtConnect1 != null) btnBtConnect1.setOnClickListener(v -> connectManualBtSlot(1));
        if (btnBtConnect2 != null) btnBtConnect2.setOnClickListener(v -> connectManualBtSlot(2));

        loadManualSlotsFromPrefs();
    }

private void setupTabsTop() {
        if (tabLayout == null) return;
        tabLayout.removeAllTabs();
        tabLayout.addTab(tabLayout.newTab().setText("MAIN"), true);
        tabLayout.addTab(tabLayout.newTab().setText("API"), false);
        tabLayout.addTab(tabLayout.newTab().setText("CONFIGURE"), false);
        tabLayout.addTab(tabLayout.newTab().setText("Support"), false);
        showPage(0);
        tabLayout.addOnTabSelectedListener(new TabLayout.OnTabSelectedListener() {
            @Override public void onTabSelected(TabLayout.Tab tab) { showPage(tab.getPosition()); }
            @Override public void onTabUnselected(TabLayout.Tab tab) {}
            @Override public void onTabReselected(TabLayout.Tab tab) {}
        });
    }

    // ✅ AJOUTÉ (6 nov 2026, demande Paul — "je cacherais toute la partie main, api, configure,
    // support... la partie Livraison et quit devrait aussi être masquée pour garder que le registre
    // actif") — mode simplifié chauffeur : null = pas encore appliqué, TRUE = barre du haut, onglets
    // et éléments de la page Main masqués ; FALSE = mode Admin (interface actuelle complète).
    private Boolean modeSimplifieApplique = null;

    /**
     * Appelé par SimplifiedDriverOverlay (toutes les 250 ms, idempotent). Ne fait que montrer/cacher
     * des vues existantes : aucune logique de l'app n'est modifiée.
     */
    public void appliquerModeSimplifie(boolean simple) {
        if (Boolean.valueOf(simple).equals(modeSimplifieApplique)) return;
        modeSimplifieApplique = simple;
        int vis = simple ? View.GONE : View.VISIBLE;
        int[] ids = { R.id.headerFilgo, R.id.tabLayout, R.id.txtActiveNode, R.id.tabRegisters,
                R.id.txtVersionBuildMain };
        for (int id : ids) {
            View v = findViewById(id);
            if (v != null) v.setVisibility(vis);
        }
        // « Afficher log global » : on utilise le champ lié au démarrage (cbShowLog), PAS
        // findViewById(R.id.cbShowLog) — le layout de l'onglet registre porte le même id et sa
        // case serait trouvée en premier (c'est pourquoi la case restait visible).
        if (cbShowLog != null) cbShowLog.setVisibility(vis);
        // Le panneau de log suit la case « Afficher log global » (comme le fait déjà l'app)
        if (logPanel != null) {
            logPanel.setVisibility(simple ? View.GONE : (cbShowLog != null && cbShowLog.isChecked() ? View.VISIBLE : View.GONE));
        }
        if (simple) showPage(0);
        masquerBarresSysteme(simple);
    }

    /**
     * Mode plein écran (9 nov 2026, demande Paul — « couvrir tout l'écran ») : en mode simplifié chauffeur, la barre
     * d'état et la barre / le dock de navigation Android sont masqués ; un glissement depuis le bord les fait
     * réapparaître un instant. Le mode Admin les remet. Aucune autre logique de l'app n'est touchée.
     */
    private void masquerBarresSysteme(boolean masquer) {
        try {
            android.view.Window w = getWindow();
            androidx.core.view.WindowInsetsControllerCompat c =
                    androidx.core.view.WindowCompat.getInsetsController(w, w.getDecorView());
            if (c == null) return;
            if (masquer) {
                c.setSystemBarsBehavior(
                        androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                c.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars());
            } else {
                c.show(androidx.core.view.WindowInsetsCompat.Type.systemBars());
            }
        } catch (Throwable t) {
            android.util.Log.w("MainActivity", "masquerBarresSysteme ERR: " + t.getMessage());
        }
    }

    /** Après une boîte de dialogue, un retour d'application ou une barre apparue un instant : on remasque. */
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && Boolean.TRUE.equals(modeSimplifieApplique)) masquerBarresSysteme(true);
    }

    public void showPage(int index) {
        // En mode simplifié, aucune autre page que Main n'est accessible (plus d'onglets pour revenir).
        if (Boolean.TRUE.equals(modeSimplifieApplique) && index != 0) {
            android.util.Log.i("MainActivity", "showPage(" + index + ") ramené à Main — mode simplifié actif");
            index = 0;
        }
        if (pageMain != null) pageMain.setVisibility(index == 0 ? View.VISIBLE : View.GONE);
        if (pageApiFace != null) pageApiFace.setVisibility(index == 1 ? View.VISIBLE : View.GONE);
        if (pageConfigure != null) pageConfigure.setVisibility(index == 2 ? View.VISIBLE : View.GONE);
        if (pageSupport != null) pageSupport.setVisibility(index == 3 ? View.VISIBLE : View.GONE);
        // ✅ AJOUTÉ (20 août 2026, demande Paul — "la connexion au registre
        // ne se fait plus automatiquement" après une validation) — filet
        // de sécurité : revenir sur Main force toujours l'expiration
        // immédiate (en plus de l'expiration automatique à 60s, ceinture
        // et bretelles).
        if (index == 0 && validationEnCoursDepuisMs != 0L) {
            android.util.Log.w("MainActivity", "showPage(Main): validationEnCoursDepuisMs était actif — forcé à expiré (filet de sécurité)");
            validationEnCoursDepuisMs = 0L;
        }
        if (index == 1) refreshApiStatus();
        if (index == 2) {
            updateMediaStatusUi();
            updateNodesStatusUi();
            refreshBondedBtList();
        }
        if (index == 3) refreshSupportEvents();
    }

    // =========================================================
    // Support tab: lecture de v_diagnostic_events (Phase 1b — 27 juillet 2026)
    // Lecture seule, thread background, curseur/DB toujours fermés en finally.
    // =========================================================
    /**
     * (Demandé 31 juillet 2026) Écran diagnostic (Support) : si le ticket filtré n'a pas
     * de détail de livraison local (BD vide pour ce ticket, ou #delivery-uid/#wo manquant),
     * avertit l'utilisateur ET tente automatiquement un pull Dataverse. Le lcrnode n'est pas
     * connu depuis cet écran (pas de contexte registre) — filtre Dataverse sur serial_id +
     * ticket_no seulement. Doit être appelée depuis un thread d'arrière-plan.
     */
    private void checkAndPullSupportMissingDetail(String ticketFilter, String serialFilter, int eventCount) {
        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow row = null;
        try {
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb lcrDb =
                    new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(getApplicationContext());
            try {
                row = lcrDb.getByTicketNo(ticketFilter);
            } finally {
                try { lcrDb.close(); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}

        boolean missing = (row == null)
                || row.woNum == null || row.woNum.isEmpty()
                || row.woIdGuid == null || row.woIdGuid.isEmpty();
        if (!missing) return; // détail déjà présent localement — rien à faire

        if (serialFilter.isEmpty()) {
            // Sans serial_id, impossible d'interroger Dataverse de façon fiable — informer seulement.
            runOnUiThread(() -> {
                if (txtSupportDiagnosis != null) {
                    txtSupportDiagnosis.setVisibility(View.VISIBLE);
                    txtSupportDiagnosis.setText((eventCount == 0
                            ? "Aucune donnée locale pour ce ticket. "
                            : "Ticket sans #delivery-uid/#wo local. ")
                            + "Entrez un serial_id pour tenter une recherche Dataverse.");
                }
            });
            return;
        }

        runOnUiThread(() -> {
            if (txtSupportDiagnosis != null) {
                txtSupportDiagnosis.setVisibility(View.VISIBLE);
                txtSupportDiagnosis.setText((eventCount == 0
                        ? "Aucune donnée locale pour ce ticket. "
                        : "Ticket sans #delivery-uid/#wo local. ") + "Tentative Dataverse...");
            }
        });

        try {
            // ✅ (fix 31 juillet 2026, demande Paul : "il ne doit JAMAIS concurrencer
            // aucun processus") — même verrou global que le push et le pull côté registre.
            MsalTokenProvider.MSAL_SERIAL_LOCK.acquire();
            try {
            MsalTokenProvider msal = new MsalTokenProvider(getApplicationContext());
            final String[] tokenHolder = {null};
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            msal.init(new MsalTokenProvider.InitCallback() {
                @Override public void onReady() {
                    msal.acquireTokenSilentFromWorker(new MsalTokenProvider.TokenCallback() {
                        @Override public void onSuccess(String token) { tokenHolder[0] = token; latch.countDown(); }
                        @Override public void onError(Exception e) { latch.countDown(); }
                    });
                }
                @Override public void onError(Exception e) { latch.countDown(); }
            });
            latch.await(8, java.util.concurrent.TimeUnit.SECONDS);

            if (tokenHolder[0] == null) {
                runOnUiThread(() -> {
                    if (txtSupportDiagnosis != null) {
                        txtSupportDiagnosis.setText("Pas de token Dataverse disponible (offline ou non connecté).");
                    }
                });
                return;
            }

            boolean found = com.pa.lcrdemo.dataverse.LcrDeliverySync.pullDeliveryByTicket(
                    getApplicationContext(), tokenHolder[0], serialFilter, null, ticketFilter);

            if (!found) {
                runOnUiThread(() -> {
                    if (txtSupportDiagnosis != null) {
                        txtSupportDiagnosis.setText("Aucune donnée trouvée (local + Dataverse) pour ce ticket.");
                    }
                });
                return;
            }

            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb lcrDb2 =
                    new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(getApplicationContext());
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow pulled;
            try {
                pulled = lcrDb2.getByTicketNo(ticketFilter);
            } finally {
                try { lcrDb2.close(); } catch (Exception ignored) {}
            }

            final com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow fPulled = pulled;

            // ✅ (demandé 31 juillet 2026) : rapatrie aussi toutes les autres transactions
            // de ce même #wo (pas seulement celle du ticket demandé).
            int nTransactions = 1;
            if (fPulled != null && fPulled.woNum != null && !fPulled.woNum.isEmpty()) {
                try {
                    nTransactions = com.pa.lcrdemo.dataverse.LcrDeliverySync.pullAllDeliveriesForWorkOrder(
                            getApplicationContext(), tokenHolder[0], fPulled.woNum, serialFilter);
                    if (nTransactions <= 0) nTransactions = 1;
                } catch (Exception ignored) {}
            }
            final int fNTransactions = nTransactions;

            // ✅ (demandé 31 juillet 2026) : rapatrie aussi les autres arrêts de la même
            // journée pour ce registre (#série), au-delà du seul #wo. Ancre de date =
            // start_utc de la livraison résolue (jamais devinée/aujourd'hui par défaut).
            int nDay = 0;
            if (fPulled != null && fPulled.startUtc != null && !fPulled.startUtc.isEmpty()) {
                try {
                    nDay = com.pa.lcrdemo.dataverse.LcrDeliverySync.pullAllDeliveriesForDay(
                            getApplicationContext(), tokenHolder[0], serialFilter, fPulled.startUtc);
                } catch (Exception ignored) {}
            }
            final int fNDay = nDay;

            runOnUiThread(() -> {
                if (txtSupportDiagnosis != null && fPulled != null) {
                    txtSupportDiagnosis.setText("Récupéré depuis Dataverse — WO=" + fPulled.woNum
                            + "  delivery-uid=" + fPulled.woNum + "-" + ticketFilter
                            + "  produit=" + fPulled.produitNo
                            + "  preset=" + fPulled.presetL
                            + "  (" + fNTransactions + " transaction(s) de ce WO, "
                            + fNDay + " livraison(s) de la journée rapatriée(s))");
                }
            });
            // Note : pas de rappel à refreshSupportEvents() ici — v_diagnostic_events
            // (delivery_event/api_trace) n'est pas alimentée par ce pull Dataverse, qui
            // écrit uniquement dans LcrDeliveryStatusDb. Un second appel n'ajouterait
            // rien et risquerait une boucle si le mapping revenait incomplet.
            } finally {
                MsalTokenProvider.MSAL_SERIAL_LOCK.release();
            } // fin verrou MSAL_SERIAL_LOCK
        } catch (Exception e) {
            runOnUiThread(() -> {
                if (txtSupportDiagnosis != null) {
                    txtSupportDiagnosis.setText("Erreur pull Dataverse: " + e.getMessage());
                }
            });
        }
    }

    // =========================================================
    // "Voir le processus lié" (demandé 3 août 2026, suite écran ticket 10905) — un attempt_id
    // regroupe déjà TOUS les événements d'une même tentative de livraison dans delivery_event
    // (voir schéma delivery_attempt/delivery_event). Cette méthode affiche cette chronologie
    // complète pour l'attempt_id de la ligne tapée, plutôt que l'événement isolé seul.
    // =========================================================
    private void showRelatedProcessDialog(long attemptId) {
        new Thread(() -> {
            // ✅ (ajouté 3 août 2026, demande Paul : "forer dans l'information jusqu'à
            // trouver les traces rx/tx") — merge de deux sources distinctes en une seule
            // chronologie: delivery_event (par attempt_id) ET log_bus_event IO_TX/IO_RX
            // (qui n'a pas de notion d'attempt_id, seulement node+temps). On dérive le
            // node à partir du ticket_no/serial_id de la tentative, puis on fenêtre la
            // recherche RX/TX sur la plage de temps réelle de cette tentative (+/- 2s de
            // marge), pour éviter de ramener le trafic BT d'AUTRES tickets sur ce node.
            java.util.List<long[]> tsOrder = new java.util.ArrayList<>(); // [0]=ts, index parallèle à lines
            java.util.List<String> lines = new java.util.ArrayList<>();
            com.pa.lcr.lcp.storage.DeliveryDb dbHelper = null;
            android.database.sqlite.SQLiteDatabase db = null;
            String ticketNoForNode = null;
            long minTs = Long.MAX_VALUE, maxTs = Long.MIN_VALUE;
            try {
                dbHelper = new com.pa.lcr.lcp.storage.DeliveryDb(getApplicationContext());
                db = dbHelper.getReadableDatabase();
                try (android.database.Cursor c = db.rawQuery(
                        "SELECT ts, event_type, event_code, event_where, detail_short, ticket_no " +
                        "FROM v_diagnostic_events WHERE attempt_id = ? ORDER BY ts ASC",
                        new String[]{String.valueOf(attemptId)})) {
                    while (c.moveToNext()) {
                        long ts = c.getLong(0);
                        String type = c.getString(1);
                        String code = c.getString(2);
                        String where = c.getString(3);
                        String detail = c.getString(4);
                        if (ticketNoForNode == null) ticketNoForNode = c.getString(5);
                        if (ts < minTs) minTs = ts;
                        if (ts > maxTs) maxTs = ts;
                        String tsFmt = android.text.format.DateFormat.format("HH:mm:ss", ts).toString();
                        StringBuilder line = new StringBuilder();
                        line.append(tsFmt).append("  ").append(code != null ? code : type).append('\n');
                        if (where != null && !where.isEmpty()) line.append("    où=").append(where).append('\n');
                        if (detail != null && !detail.isEmpty()) line.append("    ").append(detail).append('\n');
                        lines.add(line.toString());
                        tsOrder.add(new long[]{ts});
                    }
                }

                // Dérivation du node pour retrouver les traces RX/TX (log_bus_event n'a pas
                // de ticket_no, seulement node) — même logique que le point 5 (auto-derive).
                if (ticketNoForNode != null && minTs != Long.MAX_VALUE) {
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb lcrDbNode =
                        new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(getApplicationContext());
                    try {
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow rowNode =
                            lcrDbNode.getByTicketNo(ticketNoForNode);
                        if (rowNode != null && rowNode.lcrnode > 0) {
                            long windowStart = minTs - 2000, windowEnd = maxTs + 2000;
                            try (android.database.Cursor c2 = db.rawQuery(
                                    "SELECT ts, src, msg FROM log_bus_event " +
                                    "WHERE node = ? AND src IN ('IO_TX','IO_RX') AND ts BETWEEN ? AND ? " +
                                    "ORDER BY ts ASC",
                                    new String[]{String.valueOf(rowNode.lcrnode),
                                                 String.valueOf(windowStart), String.valueOf(windowEnd)})) {
                                while (c2.moveToNext()) {
                                    long ts2 = c2.getLong(0);
                                    String src2 = c2.getString(1);
                                    String msg2 = c2.getString(2);
                                    String tsFmt2 = android.text.format.DateFormat.format("HH:mm:ss", ts2).toString();
                                    // ✅ AJOUTÉ (11 août 2026, demande Paul —
                                    // "il faut que dans le support qu'on
                                    // puisse dynamiquement traduire les tx
                                    // et rx") — décodage best-effort ajouté
                                    // en plus du hex brut, jamais en
                                    // remplacement (le hex reste toujours
                                    // visible pour vérification).
                                    String traduction = "";
                                    if (("IO_TX".equals(src2) || "IO_RX".equals(src2)) && msg2 != null) {
                                        String hexOnly = msg2.replaceFirst("^(TX|RX):\\s*", "");
                                        String dir = "IO_TX".equals(src2) ? "TX" : "RX";
                                        com.pa.lcr.lcp.LcpFrameDecoder.DecodedFrame df =
                                            com.pa.lcr.lcp.LcpFrameDecoder.decode(hexOnly, dir);
                                        if (df != null) traduction = "\n    → " + df.resume;
                                    }
                                    lines.add(tsFmt2 + "  [" + src2 + "]\n    " + (msg2 != null ? msg2 : "") + traduction + "\n");
                                    tsOrder.add(new long[]{ts2});
                                }
                            }
                        }
                    } finally {
                        try { lcrDbNode.close(); } catch (Exception ignored) {}
                    }
                }
            } catch (Exception e) {
                lines.add("Erreur lecture processus lié: " + e.getMessage());
                tsOrder.add(new long[]{0});
            } finally {
                if (db != null) try { db.close(); } catch (Exception ignored) {}
                if (dbHelper != null) try { dbHelper.close(); } catch (Exception ignored) {}
            }

            // Fusion chronologique des deux sources
            Integer[] idx = new Integer[lines.size()];
            for (int i = 0; i < idx.length; i++) idx[i] = i;
            java.util.Arrays.sort(idx, (a, b) -> Long.compare(tsOrder.get(a)[0], tsOrder.get(b)[0]));
            StringBuilder sb = new StringBuilder();
            for (int i : idx) sb.append(lines.get(i)).append('\n');

            final String text = sb.length() > 0 ? sb.toString() : "Aucun autre événement pour ce processus.";
            runOnUiThread(() -> {
                android.widget.TextView tv = new android.widget.TextView(this);
                tv.setText(text);
                tv.setTextIsSelectable(true);
                int pad = (int) (16 * getResources().getDisplayMetrics().density);
                tv.setPadding(pad, pad, pad, pad);
                android.widget.ScrollView scroll = new android.widget.ScrollView(this);
                scroll.addView(tv);
                new android.app.AlertDialog.Builder(this)
                        .setTitle("Processus lié + RX/TX (attempt_id=" + attemptId + ")")
                        .setView(scroll)
                        .setPositiveButton("Fermer", null)
                        .show();
            });
        }, "SupportRelatedProcess").start();
    }

    // ✅ (ajouté 3 août 2026, demande Paul : "faire un copier coller de l'ensemble des
    // lignes... plus facile de te montrer ce que j'ai") — sérialise la liste actuellement
    // affichée (après filtres/erreurs-seulement déjà appliqués) en texte brut, une ligne
    // par événement (en-tête + détail), et la met sur le presse-papier système.
    private void copySupportListToClipboard() {
        if (lastSupportHeaders.isEmpty()) {
            Toast.makeText(this, "Rien à copier — rafraîchis d'abord la liste", Toast.LENGTH_SHORT).show();
            return;
        }
        StringBuilder sb = new StringBuilder();
        String ticketFilterNow = (edtSupportTicketFilter != null) ? edtSupportTicketFilter.getText().toString().trim() : "";
        String nodeFilterNow = (edtSupportNodeFilter != null) ? edtSupportNodeFilter.getText().toString().trim() : "";
        // ✅ (ajouté 3 août 2026, demande Paul : "je veux faire une sélection") — si des
        // lignes sont cochées en mode sélection, ne copier QUE celles-là; sinon, tout copier
        // comme avant (comportement inchangé quand la sélection n'est pas utilisée).
        boolean useSelection = !supportSelectedPositions.isEmpty();
        int copiedCount = useSelection ? supportSelectedPositions.size() : lastSupportHeaders.size();
        sb.append("=== Support LCR — ticket=").append(ticketFilterNow.isEmpty() ? "—" : ticketFilterNow)
          .append(" node=").append(nodeFilterNow.isEmpty() ? "—" : nodeFilterNow)
          .append(useSelection ? " (sélection : " : " (")
          .append(copiedCount).append(" événements) ===\n\n");
        for (int i = 0; i < lastSupportHeaders.size(); i++) {
            if (useSelection && !supportSelectedPositions.contains(i)) continue;
            sb.append(lastSupportHeaders.get(i)).append('\n');
            String d = (i < lastSupportDetails.size()) ? lastSupportDetails.get(i) : "";
            if (d != null && !d.isEmpty()) sb.append("    ").append(d).append('\n');
        }
        android.content.ClipboardManager clipboard =
            (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        android.content.ClipData clip = android.content.ClipData.newPlainText("Support LCR", sb.toString());
        clipboard.setPrimaryClip(clip);
        Toast.makeText(this, copiedCount + " événement(s) copié(s)", Toast.LENGTH_SHORT).show();
    }

    // =========================================================
    // ✅ (ajouté 3 août 2026, demande Paul : "vérifier automatiquement que les 3 sources
    // concordent — détecter les incohérences") — compare local (LcrDeliveryStatusDb),
    // backup JSON (LocalDeliveryBackup) et Dataverse (peekDeliveryByTicket, LECTURE SEULE,
    // aucune écriture) pour un même ticket_no. Rapporte chaque source trouvée/absente et
    // toute divergence sur net_l/gross_l/wo_num.
    // =========================================================
    private void runCoherenceCheck() {
        String ticketNo = (edtSupportTicketFilter != null) ? edtSupportTicketFilter.getText().toString().trim() : "";
        String serialId = (edtSupportSerialFilter != null) ? edtSupportSerialFilter.getText().toString().trim() : "";
        if (ticketNo.isEmpty()) {
            Toast.makeText(this, "Entrez un ticket_no avant de vérifier la cohérence", Toast.LENGTH_SHORT).show();
            return;
        }
        if (txtSupportDiagnosis != null) {
            txtSupportDiagnosis.setVisibility(View.VISIBLE);
            txtSupportDiagnosis.setText("Vérification cohérence en cours (local + backup + Dataverse)...");
        }

        new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            sb.append("=== Cohérence ticket=").append(ticketNo).append(" ===\n\n");
            final String[] localSerialHolder = {null};

            // 1) Local
            Double localNet = null, localGross = null;
            String localWo = null;
            try {
                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb lcrDb =
                    new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(getApplicationContext());
                try {
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow row = lcrDb.getByTicketNo(ticketNo);
                    if (row != null) {
                        localNet = row.netL; localGross = row.grossL; localWo = row.woNum;
                        sb.append("LOCAL (BD) : trouvé — net=").append(row.netL)
                          .append(" gross=").append(row.grossL)
                          .append(" wo=").append(row.woNum)
                          .append(" sync=").append(row.syncStatus).append('\n');
                        if (row.serialId != null) localSerialHolder[0] = row.serialId;
                    } else {
                        sb.append("LOCAL (BD) : ABSENT\n");
                    }
                } finally {
                    try { lcrDb.close(); } catch (Exception ignored) {}
                }
            } catch (Exception e) {
                sb.append("LOCAL (BD) : erreur lecture — ").append(e.getMessage()).append('\n');
            }

            // 2) Backup JSON
            Double backupNet = null, backupGross = null;
            String backupWo = null;
            try {
                com.pa.lcr.lcp.storage.LocalDeliveryBackup.BackupMatch match =
                    com.pa.lcr.lcp.storage.LocalDeliveryBackup.findLatestByTicketNo(getApplicationContext(), ticketNo);
                if (match != null) {
                    backupNet = match.json.optDouble("net_l", Double.NaN);
                    backupGross = match.json.optDouble("gross_l", Double.NaN);
                    backupWo = match.json.optString("wo_num", "");
                    sb.append("BACKUP (JSON) : trouvé — net=").append(backupNet)
                      .append(" gross=").append(backupGross)
                      .append(" wo=").append(backupWo)
                      .append(" (backup_ts=").append(match.backupTs).append(")\n");
                } else {
                    sb.append("BACKUP (JSON) : ABSENT\n");
                }
            } catch (Exception e) {
                sb.append("BACKUP (JSON) : erreur lecture — ").append(e.getMessage()).append('\n');
            }

            // 3) Dataverse (lecture seule)
            Double dvNet = null, dvGross = null;
            String dvWo = null;
            String effectiveSerial = serialId.isEmpty() ? localSerialHolder[0] : serialId;
            if (effectiveSerial == null || effectiveSerial.isEmpty()) {
                sb.append("DATAVERSE : impossible de vérifier — aucun serial_id disponible " +
                        "(remplis le champ serial_id, ou assure-toi que la ligne locale en a un)\n");
            } else {
                try {
                    MsalTokenProvider.MSAL_SERIAL_LOCK.acquire();
                    try {
                        MsalTokenProvider msal = new MsalTokenProvider(getApplicationContext());
                        final String[] tokenHolder = {null};
                        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                        msal.init(new MsalTokenProvider.InitCallback() {
                            @Override public void onReady() {
                                msal.acquireTokenSilentFromWorker(new MsalTokenProvider.TokenCallback() {
                                    @Override public void onSuccess(String token) { tokenHolder[0] = token; latch.countDown(); }
                                    @Override public void onError(Exception e) { latch.countDown(); }
                                });
                            }
                            @Override public void onError(Exception e) { latch.countDown(); }
                        });
                        latch.await(8, java.util.concurrent.TimeUnit.SECONDS);

                        if (tokenHolder[0] == null) {
                            sb.append("DATAVERSE : pas de token disponible (offline ou non connecté)\n");
                        } else {
                            org.json.JSONObject d = com.pa.lcrdemo.dataverse.LcrDeliverySync.peekDeliveryByTicket(
                                getApplicationContext(), tokenHolder[0], effectiveSerial, null, ticketNo);
                            if (d != null) {
                                dvNet = d.optDouble("filgo_net_l", Double.NaN);
                                dvGross = d.optDouble("filgo_gross_l", Double.NaN);
                                dvWo = d.optString("filgo_wo_num", "");
                                sb.append("DATAVERSE : trouvé — net=").append(dvNet)
                                  .append(" gross=").append(dvGross)
                                  .append(" wo=").append(dvWo).append('\n');
                            } else {
                                sb.append("DATAVERSE : ABSENT (jamais poussé, ou push échoué)\n");
                            }
                        }
                    } finally {
                        MsalTokenProvider.MSAL_SERIAL_LOCK.release();
                    }
                } catch (Exception e) {
                    sb.append("DATAVERSE : erreur — ").append(e.getMessage()).append('\n');
                }
            }

            // 4) Comparaison
            sb.append("\n--- Comparaison ---\n");
            java.util.List<Double> nets = new java.util.ArrayList<>();
            java.util.List<Double> grosses = new java.util.ArrayList<>();
            if (localNet != null) nets.add(localNet);
            if (backupNet != null && !backupNet.isNaN()) nets.add(backupNet);
            if (dvNet != null && !dvNet.isNaN()) nets.add(dvNet);
            if (localGross != null) grosses.add(localGross);
            if (backupGross != null && !backupGross.isNaN()) grosses.add(backupGross);
            if (dvGross != null && !dvGross.isNaN()) grosses.add(dvGross);

            boolean netOk = nets.size() <= 1 || allClose(nets);
            boolean grossOk = grosses.size() <= 1 || allClose(grosses);
            int sourcesFound = (localNet != null ? 1 : 0) + (backupNet != null ? 1 : 0) + (dvNet != null ? 1 : 0);

            if (sourcesFound == 0) {
                sb.append("⚠ AUCUNE source n'a de données pour ce ticket — rien à comparer.\n");
            } else if (sourcesFound == 1) {
                sb.append("ℹ Une seule source a des données — pas de comparaison possible, " +
                        "mais pas forcément un problème (ex: livraison très récente, sync en attente).\n");
            } else if (netOk && grossOk) {
                sb.append("✅ COHÉRENT — les ").append(sourcesFound)
                  .append(" sources trouvées concordent (net/gross identiques).\n");
            } else {
                sb.append("❌ INCOHÉRENCE DÉTECTÉE — les valeurs net/gross diffèrent entre les sources.\n");
            }

            final String text = sb.toString();
            runOnUiThread(() -> {
                if (txtSupportDiagnosis != null) {
                    txtSupportDiagnosis.setVisibility(View.VISIBLE);
                    txtSupportDiagnosis.setText(text);
                }
            });
        }, "SupportCoherenceCheck").start();
    }

    private static boolean allClose(java.util.List<Double> values) {
        double first = values.get(0);
        for (double v : values) {
            if (Math.abs(v - first) > 0.05) return false; // tolérance 0.05L (arrondi)
        }
        return true;
    }

    private void refreshSupportEvents() {
        final String ticketFilter = (edtSupportTicketFilter != null)
                ? edtSupportTicketFilter.getText().toString().trim() : "";
        final String serialFilter = (edtSupportSerialFilter != null)
                ? edtSupportSerialFilter.getText().toString().trim() : "";
        final String nodeFilter = (edtSupportNodeFilter != null)
                ? edtSupportNodeFilter.getText().toString().trim() : "";
        // ✅ AJOUTÉ (7 août 2026, demande Paul — "un espace pour chercher par
        // mot-clé genre firmware") — recherche libre, appliquée en plus des
        // autres filtres, sur le texte complet de chaque événement.
        final String keywordFilter = (edtSupportKeywordFilter != null)
                ? edtSupportKeywordFilter.getText().toString().trim() : "";

        new Thread(() -> {
            // Chaque entrée : {ts, header, detail} — fusionné ensuite avec log_bus_event et trié
            final java.util.List<Object[]> rows = new java.util.ArrayList<>();
            com.pa.lcr.lcp.storage.DeliveryDb dbHelper = null;
            android.database.sqlite.SQLiteDatabase db = null;
            android.database.Cursor c = null;
            try {
                dbHelper = new com.pa.lcr.lcp.storage.DeliveryDb(getApplicationContext());
                db = dbHelper.getReadableDatabase();

                StringBuilder sql = new StringBuilder(
                        "SELECT ts, serial_id, ticket_no, event_type, event_code, event_where, detail_short, attempt_id, level " +
                        "FROM v_diagnostic_events WHERE 1=1 ");
                java.util.List<String> args = new java.util.ArrayList<>();
                // ✅ FIX (4 août 2026, demande Paul — "ceci touche directement la couche
                // support") — v_diagnostic_events inclut maintenant log_bus_event en 3e
                // branche (voir DeliveryDb.createDiagnosticEventsView, v21). Ces lignes
                // n'ont ni ticket_no ni serial_id (scopées par node uniquement) — le filtre
                // ticket doit donc les laisser passer plutôt que les exclure, sinon elles
                // redeviennent invisibles dès qu'un filtre ticket est actif. Dérivation
                // node→ticket conservée (ancienne fusion manuelle) mais appliquée ICI comme
                // filtre unique, pour ne plus dupliquer les lignes log_bus_event.
                String effectiveNodeFilter0 = nodeFilter;
                if (effectiveNodeFilter0.isEmpty() && !ticketFilter.isEmpty()) {
                    try {
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb lcrDbNode0 =
                            new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(getApplicationContext());
                        try {
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow rowNode0 =
                                lcrDbNode0.getByTicketNo(ticketFilter);
                            if (rowNode0 != null && rowNode0.lcrnode > 0) {
                                effectiveNodeFilter0 = String.valueOf(rowNode0.lcrnode);
                            }
                        } finally {
                            try { lcrDbNode0.close(); } catch (Exception ignored) {}
                        }
                    } catch (Exception ignored) {}
                }
                boolean hasTicket = !ticketFilter.isEmpty();
                boolean hasNode = !effectiveNodeFilter0.isEmpty();
                if (hasTicket && hasNode) {
                    sql.append("AND (ticket_no = ? OR (event_type = 'LOG_BUS' AND event_where = ?)) ");
                    args.add(ticketFilter);
                    args.add("LogBus(node=" + effectiveNodeFilter0 + ")");
                } else if (hasTicket) {
                    sql.append("AND ticket_no = ? ");
                    args.add(ticketFilter);
                } else if (hasNode) {
                    // Filtre node seul (sans ticket) : ne restreint QUE les lignes LOG_BUS —
                    // les événements ticket-scopés (delivery_event/api_trace) n'ont pas de
                    // notion de node dans cette vue, donc ils restent visibles peu importe
                    // le node filtré (comportement identique à avant ce fix : le filtre node
                    // seul n'a jamais restreint les événements par ticket).
                    sql.append("AND (event_type != 'LOG_BUS' OR event_where = ?) ");
                    args.add("LogBus(node=" + effectiveNodeFilter0 + ")");
                }
                if (!serialFilter.isEmpty()) {
                    sql.append("AND serial_id = ? ");
                    args.add(serialFilter);
                }
                // ✅ AJOUTÉ (7 août 2026, demande Paul — "un espace pour
                // chercher par mot-clé genre firmware") — recherche libre
                // sur le texte complet (event_code, event_where,
                // detail_short) — insensible à la casse via LIKE + %...%.
                if (!keywordFilter.isEmpty()) {
                    sql.append("AND (detail_short LIKE ? OR event_code LIKE ? OR event_where LIKE ?) ");
                    String kw = "%" + keywordFilter + "%";
                    args.add(kw);
                    args.add(kw);
                    args.add(kw);
                }
                sql.append("ORDER BY ts DESC LIMIT 300");

                c = db.rawQuery(sql.toString(), args.toArray(new String[0]));
                while (c.moveToNext()) {
                    long ts = c.getLong(0);
                    String serialId = c.getString(1);
                    String ticketNo = c.getString(2);
                    String eventType = c.getString(3);
                    String eventCode = c.getString(4);
                    String eventWhere = c.getString(5);
                    String detailShort = c.getString(6);
                    Long attemptId = c.isNull(7) ? null : c.getLong(7);
                    // ✅ FIX (6 août 2026, demande Paul — "je veux vraiment
                    // voir de manière évidente que s'il y a une erreur je
                    // veux un affichage couleur... le niveau de support à
                    // faire interagir") — level était calculé dans la vue
                    // v_diagnostic_events depuis le tout début, mais jamais
                    // sélectionné ici — donc jamais transporté jusqu'à
                    // l'écran. Ajouté à la ligne pour permettre le code
                    // couleur ci-dessous (voir SupportEventAdapter).
                    String level = c.isNull(8) ? "INFO" : c.getString(8);

                    String tsFmt = android.text.format.DateFormat.format("MM-dd HH:mm:ss", ts).toString();
                    // ✅ FIX (7 août 2026, demande Paul — "une colonne après
                    // le timestamp avec le ticket_number associé") — avant ce
                    // fix, le ticket_no était relégué à la toute fin de la
                    // ligne entre crochets, facile à manquer. Déplacé juste
                    // après le timestamp, avec une largeur fixe (padStart)
                    // pour qu'il s'aligne comme une vraie colonne d'une ligne
                    // à l'autre — txtRowHeader utilise déjà une police à
                    // espacement fixe (monospace), donc l'alignement visuel
                    // fonctionne directement sans changer le layout XML.
                    String ticketCol = ticketNo != null && !ticketNo.trim().isEmpty() ? ticketNo.trim() : "—";
                    if (ticketCol.length() > 10) ticketCol = ticketCol.substring(0, 10);
                    String header = tsFmt + "  [" + String.format(java.util.Locale.ROOT, "%-10s", ticketCol) + "]  "
                            + (eventCode != null ? eventCode : eventType);
                    String detail = (serialId != null ? "serial=" + serialId + "  " : "")
                            + (eventWhere != null ? "où=" + eventWhere + "  " : "")
                            + (detailShort != null ? detailShort : "");
                    // ✅ (ajouté 3 août 2026, demande Paul : "voir tout le processus lié") —
                    // attemptId nullable transporté jusqu'à la ligne, pour permettre au clic
                    // sur une ligne de retrouver tous les événements de la MÊME tentative
                    // (delivery_attempt), triés chronologiquement — pas juste cette ligne isolée.
                    rows.add(new Object[]{ts, header, detail, attemptId, level});
                }
            } catch (Exception e) {
                rows.add(new Object[]{System.currentTimeMillis(), "Erreur lecture v_diagnostic_events",
                        String.valueOf(e.getMessage()), null});
            } finally {
                if (c != null) try { c.close(); } catch (Exception ignored) {}
                if (db != null) try { db.close(); } catch (Exception ignored) {}
                if (dbHelper != null) try { dbHelper.close(); } catch (Exception ignored) {}
            }

            // Tri global décroissant par ts (le plus récent en premier), toutes sources confondues
            rows.sort((a, b) -> Long.compare((Long) b[0], (Long) a[0]));

            // ✅ (ajouté 3 août 2026, demande Paul : "afficher les enregistrements qui
            // sont en erreur pour visualiser facilement les erreurs") — filtre client
            // simple sur le texte déjà assemblé (header+détail), plutôt que sur la
            // colonne "level" seule : la branche api_trace de v_diagnostic_events fixe
            // TOUJOURS level='INFO' (même pour un push Dataverse échoué, voir
            // DATAVERSE_PUSH_FAILED), donc filtrer sur level manquerait ces cas. Un
            // filtre texte large (ERR/FAIL) couvre ERR_IO, JOBGET_READ_FAIL,
            // CONTINUE_RUN_FAIL, "push ERR", etc. — peu importe la source.
            final boolean errorsOnly = (chkSupportErrorsOnly != null) && chkSupportErrorsOnly.isChecked();
            final java.util.List<Object[]> filteredRows;
            if (errorsOnly) {
                filteredRows = new java.util.ArrayList<>();
                for (Object[] r : rows) {
                    String h = String.valueOf(r[1]).toUpperCase(java.util.Locale.ROOT);
                    String d = String.valueOf(r[2]).toUpperCase(java.util.Locale.ROOT);
                    String lvl = String.valueOf(r[4]).toUpperCase(java.util.Locale.ROOT);
                    // ✅ FIX (6 août 2026) — la colonne level (corrigée en DB v22) est
                    // maintenant fiable — utilisée en priorité, avec le filtre texte
                    // large en filet de sécurité pour les cas non couverts par level
                    // (ex. api_trace, toujours 'INFO' même en échec — voir commentaire
                    // plus haut).
                    if ("ERROR".equals(lvl) || "WARN".equals(lvl)
                            || h.contains("ERR") || h.contains("FAIL") || d.contains("ERR") || d.contains("FAIL")) {
                        filteredRows.add(r);
                    }
                }
            } else {
                filteredRows = rows;
            }

            // ✅ AJOUTÉ (11 août 2026, demande Paul — "filtrer par
            // ERROR/WARN/CONNECT/DISCONNECT/TEST/INFO") — appliqué APRÈS le
            // filtre "erreurs seulement" existant, sur le même index de
            // colonne (level, index 4) — les deux filtres se combinent
            // plutôt que de s'exclure.
            final String niveauChoisi = (spnSupportLevelFilter != null && spnSupportLevelFilter.getSelectedItemPosition() > 0)
                    ? String.valueOf(spnSupportLevelFilter.getSelectedItem()) : null;
            final java.util.List<Object[]> filteredRowsNiveau;
            if (niveauChoisi != null) {
                filteredRowsNiveau = new java.util.ArrayList<>();
                for (Object[] r : filteredRows) {
                    String lvl = String.valueOf(r[4]).toUpperCase(java.util.Locale.ROOT);
                    if (niveauChoisi.equals(lvl)) filteredRowsNiveau.add(r);
                }
            } else {
                filteredRowsNiveau = filteredRows;
            }

            final java.util.List<String> headers = new java.util.ArrayList<>();
            final java.util.List<String> details = new java.util.ArrayList<>();
            final java.util.List<Long> attemptIds = new java.util.ArrayList<>();
            final java.util.List<String> levels = new java.util.ArrayList<>();
            for (Object[] r : filteredRowsNiveau) {
                headers.add((String) r[1]);
                details.add((String) r[2]);
                attemptIds.add(r.length > 3 ? (Long) r[3] : null);
                levels.add(r.length > 4 ? (String) r[4] : "INFO");
            }
            int count = filteredRowsNiveau.size();

            // ✅ (demandé 31 juillet 2026) : si un ticket est filtré et que la BD locale
            // est vide pour lui, OU qu'il n'a pas de #delivery-uid/#wo, avertir et tenter
            // automatiquement un pull Dataverse.
            if (!ticketFilter.isEmpty()) {
                checkAndPullSupportMissingDetail(ticketFilter, serialFilter, count);
            }

            final int finalCount = count;
            // ✅ AJOUTÉ (11 août 2026, demande Paul — "une note dynamique du
            // niveau de support") — calculée sur les mêmes lignes que celles
            // affichées à l'écran (donc réactive aux filtres ticket/serial/
            // node/mot-clé/erreurs-seulement déjà actifs). Compte simple par
            // niveau, sur les 300 événements les plus récents (déjà la
            // limite de la requête).
            int nbErrors = 0, nbWarns = 0;
            for (String lvl : levels) {
                if ("ERROR".equals(lvl)) nbErrors++;
                else if ("WARN".equals(lvl)) nbWarns++;
            }
            final String noteTexte;
            final int noteCouleur;
            if (nbErrors == 0 && nbWarns == 0) {
                noteTexte = "🟢 Note support : A — Excellent (aucune erreur/avertissement)";
                noteCouleur = 0xFF2E7D32;
            } else if (nbErrors == 0 && nbWarns <= 3) {
                noteTexte = "🟢 Note support : B — Bon (" + nbWarns + " avertissement" + (nbWarns > 1 ? "s" : "") + ")";
                noteCouleur = 0xFF558B2F;
            } else if (nbErrors <= 3) {
                noteTexte = "🟡 Note support : C — Attention (" + nbErrors + " erreur" + (nbErrors > 1 ? "s" : "")
                    + ", " + nbWarns + " avertissement" + (nbWarns > 1 ? "s" : "") + ")";
                noteCouleur = 0xFFF9A825;
            } else if (nbErrors <= 10) {
                noteTexte = "🟠 Note support : D — Problématique (" + nbErrors + " erreurs, " + nbWarns + " avertissements)";
                noteCouleur = 0xFFE65100;
            } else {
                noteTexte = "🔴 Note support : F — Critique (" + nbErrors + " erreurs, " + nbWarns + " avertissements)";
                noteCouleur = 0xFFC62828;
            }
            runOnUiThread(() -> {
                if (txtSupportCount != null) {
                    txtSupportCount.setText(finalCount + " événement" + (finalCount > 1 ? "s" : ""));
                }
                if (txtSupportNote != null) {
                    txtSupportNote.setText(noteTexte);
                    txtSupportNote.setTextColor(noteCouleur);
                }
                if (listSupportEvents != null) {
                    lastSupportHeaders.clear();
                    lastSupportHeaders.addAll(headers);
                    lastSupportDetails.clear();
                    lastSupportDetails.addAll(details);
                    supportSelectedPositions.clear(); // ✅ nouvelle liste = sélection réinitialisée
                    SupportEventAdapter adapter = new SupportEventAdapter(this, headers, details, levels, supportSelectedPositions);
                    listSupportEvents.setAdapter(adapter);
                    // ✅ AJOUTÉ (11 août 2026, demande Paul — "Support devrait
                    // se rafraîchir tout seul et montrer un badge ✅, mais on
                    // a besoin de voir aussi le détail du log") — passe
                    // automatique en arrière-plan, sans clic requis : pour
                    // chaque ticket [WO-DETECT] UNIQUE actuellement affiché,
                    // une vraie recherche BD en direct détermine s'il est
                    // résolu MAINTENANT — le badge s'AJOUTE au détail
                    // existant (jamais en remplacement), donc le contexte
                    // complet du log reste toujours visible.
                    verifierResolutionWoDetectEnArrierePlan(headers, details, adapter);
                    // ✅ (ajouté 3 août 2026, demande Paul : "voir tout le processus lié" /
                    // "je veux faire une sélection") — en mode sélection, taper une ligne
                    // la coche/décoche au lieu d'ouvrir le dialogue "processus lié".
                    listSupportEvents.setOnItemClickListener((parent, view, position, id) -> {
                        if (supportSelectionMode) {
                            if (!supportSelectedPositions.remove(position)) {
                                supportSelectedPositions.add(position);
                            }
                            adapter.notifyDataSetChanged();
                            return;
                        }
                        // ✅ AJOUTÉ (11 août 2026, demande Paul — "on pourrait
                        // indiquer pas encore résolu dynamiquement en
                        // faisant la recherche BD en cliquant dessus") —
                        // pour une ligne [WO-DETECT], un clic déclenche une
                        // vraie recherche BD EN DIRECT (pas juste l'ancien
                        // texte figé du log) pour dire clairement si ce
                        // ticket est résolu MAINTENANT ou toujours pas.
                        String detailClique = (position < lastSupportDetails.size())
                            ? lastSupportDetails.get(position) : "";
                        String headerClique = (position < lastSupportHeaders.size())
                            ? lastSupportHeaders.get(position) : "";
                        if ((headerClique + detailClique).contains("WO-DETECT")) {
                            java.util.regex.Matcher m = java.util.regex.Pattern
                                .compile("ticket=(\\S+)").matcher(headerClique + " " + detailClique);
                            if (m.find()) {
                                final String ticketClique = m.group(1);
                                Toast.makeText(this, "Vérification en direct pour ticket=" + ticketClique + "...",
                                    Toast.LENGTH_SHORT).show();
                                new Thread(() -> {
                                    String resultat;
                                    try {
                                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbLive =
                                            new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(getApplicationContext());
                                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow rowLive;
                                        try { rowLive = dbLive.getByTicketNo(ticketClique); }
                                        finally { try { dbLive.close(); } catch (Exception ignored) {} }
                                        if (rowLive != null && rowLive.woNum != null && !rowLive.woNum.isEmpty()) {
                                            resultat = "✅ RÉSOLU maintenant — WO=" + rowLive.woNum
                                                + " (source=" + rowLive.source + ")";
                                        } else {
                                            resultat = "❌ Toujours NON résolu pour ticket=" + ticketClique;
                                        }
                                    } catch (Exception e) {
                                        resultat = "Vérification échouée: " + e.getMessage();
                                    }
                                    final String fResultat = resultat;
                                    runOnUiThread(() -> Toast.makeText(this, fResultat, Toast.LENGTH_LONG).show());
                                }, "WoDetectLiveCheck").start();
                                return;
                            }
                        }
                        Long attemptId = (position < attemptIds.size()) ? attemptIds.get(position) : null;
                        if (attemptId == null) {
                            Toast.makeText(this,
                                "Aucun processus lié pour cet événement (source LogBus ou API_TRACE)",
                                Toast.LENGTH_SHORT).show();
                            return;
                        }
                        showRelatedProcessDialog(attemptId);
                    });
                }
            });
        }, "SupportEventsLoader").start();
    }

    /** ✅ AJOUTÉ (11 août 2026, demande Paul) — passe automatique en
     *  arrière-plan : pour chaque ticket [WO-DETECT] unique visible à
     *  l'écran, une vraie recherche BD en direct détermine s'il est résolu
     *  MAINTENANT. Regroupe par ticket unique pour éviter une requête
     *  redondante par ligne répétée. Le badge s'AJOUTE au détail existant
     *  (jamais en remplacement) — le contexte du log original reste
     *  toujours visible en plus du statut en direct. */
    private void verifierResolutionWoDetectEnArrierePlan(java.util.List<String> headersSnapshot,
            java.util.List<String> detailsSnapshot, SupportEventAdapter adapterCible) {
        new Thread(() -> {
            try {
                // 1) Regrouper les positions par ticket unique
                java.util.Map<String, java.util.List<Integer>> positionsParTicket = new java.util.HashMap<>();
                java.util.regex.Pattern p = java.util.regex.Pattern.compile("ticket=(\\S+)");
                for (int i = 0; i < headersSnapshot.size(); i++) {
                    String combine = headersSnapshot.get(i) + " " + detailsSnapshot.get(i);
                    if (!combine.contains("WO-DETECT")) continue;
                    java.util.regex.Matcher m = p.matcher(combine);
                    if (!m.find()) continue;
                    String ticket = m.group(1);
                    positionsParTicket.computeIfAbsent(ticket, k -> new java.util.ArrayList<>()).add(i);
                }
                if (positionsParTicket.isEmpty()) return;

                // 2) Une seule vraie requête BD par ticket unique
                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbLive =
                    new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(getApplicationContext());
                java.util.Map<String, String> badgeParTicket = new java.util.HashMap<>();
                try {
                    for (String ticket : positionsParTicket.keySet()) {
                        try {
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow row = dbLive.getByTicketNo(ticket);
                            if (row != null && row.woNum != null && !row.woNum.isEmpty()) {
                                badgeParTicket.put(ticket, "  ✅ Résolu maintenant — WO=" + row.woNum);
                            } else {
                                badgeParTicket.put(ticket, "  ❌ Toujours non résolu");
                            }
                        } catch (Exception e) {
                            badgeParTicket.put(ticket, "  ⚠ Vérification échouée");
                        }
                    }
                } finally {
                    try { dbLive.close(); } catch (Exception ignored) {}
                }

                // 3) Appliquer le badge à TOUTES les lignes de ce ticket, en AJOUT
                for (Map.Entry<String, java.util.List<Integer>> e : positionsParTicket.entrySet()) {
                    String badge = badgeParTicket.get(e.getKey());
                    if (badge == null) continue;
                    for (int pos : e.getValue()) {
                        if (pos < detailsSnapshot.size()) {
                            detailsSnapshot.set(pos, detailsSnapshot.get(pos) + badge);
                        }
                    }
                }

                runOnUiThread(() -> {
                    // Ne rafraîchit que si l'adaptateur affiché est toujours le même
                    // (évite d'écraser un refresh plus récent lancé entre-temps).
                    if (listSupportEvents != null && listSupportEvents.getAdapter() == adapterCible) {
                        adapterCible.notifyDataSetChanged();
                    }
                });
            } catch (Exception ignored) {}
        }, "WoDetectAutoResolveCheck").start();
    }

    // =========================================================
    // Diagnostic rules engine (Phase 2 — 27 juillet 2026)
    // Exige un ticket_no dans le filtre : les règles corrèlent une chronologie par ticket.
    // =========================================================
    /**
     * Lexique des niveaux support et couches de diagnostic (demandé 31 juillet 2026) —
     * explique ce que veulent dire les deux valeurs affichées par "Diagnostiquer", pour
     * que support/utilisateur sache comment les interpréter sans avoir à demander.
     */
    /**
     * (Demandé 31 juillet 2026, suite à la perte du ticket 10898) — Restaure les livraisons
     * depuis les backups JSON dans Téléchargements (écrits par LocalDeliveryBackup à chaque
     * livraison, survivent à une désinstallation). Confirmation demandée avant d'agir —
     * ça modifie la BD locale (insertions).
     */
    private void confirmAndRunRestoreBackup() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("Restaurer depuis backup")
                .setMessage("Ceci va chercher les livraisons sauvegardées dans Téléchargements " +
                        "et réinsérer localement celles qui manquent (en attente de synchronisation " +
                        "vers Dataverse). Les livraisons déjà présentes localement ne seront jamais " +
                        "écrasées.\n\nContinuer ?")
                .setPositiveButton("Restaurer", (d, w) -> runRestoreBackup())
                .setNegativeButton("Annuler", null)
                .show();
    }

    private void runRestoreBackup() {
        if (txtSupportRestoreStatus != null) {
            txtSupportRestoreStatus.setText("Restauration en cours...");
        }
        com.pa.lcr.lcp.storage.LocalDeliveryBackup.restoreAllAsync(getApplicationContext(),
                (restored, skipped, failed, messages) -> runOnUiThread(() -> {
                    if (txtSupportRestoreStatus != null) {
                        txtSupportRestoreStatus.setText(restored + " restaurée(s), "
                                + skipped + " déjà présente(s), " + failed + " erreur(s)");
                    }
                    if (restored > 0) {
                        // Les lignes restaurées sont en PENDING — déclenche une tentative
                        // de push immédiate plutôt que d'attendre le prochain cycle.
                        try {
                            com.pa.lcrdemo.dataverse.DeliverySyncScheduler.triggerNow(getApplicationContext());
                        } catch (Exception ignored) {}
                        Toast.makeText(this, restored + " livraison(s) restaurée(s) — synchronisation lancée",
                                Toast.LENGTH_LONG).show();
                    } else if (failed > 0) {
                        Toast.makeText(this, "Restauration terminée avec des erreurs — voir détails",
                                Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(this, "Aucune livraison à restaurer trouvée", Toast.LENGTH_SHORT).show();
                    }
                    // ✅ AJOUTÉ (9 sept 2026, demande Paul — "j'ai tous les
                    // fichiers json depuis ce matin, il faut garder que les
                    // trois dernières livraisons") — enchaîné après la
                    // restauration (jamais avant : on ne nettoie qu'une fois
                    // certain que rien de PENDING n'a été manqué). Ne
                    // supprime que les fichiers déjà SYNCED au-delà des 3
                    // livraisons les plus récentes — jamais un PENDING, peu
                    // importe son âge.
                    if (txtSupportRestoreStatus != null) {
                        txtSupportRestoreStatus.setText(txtSupportRestoreStatus.getText() + " — nettoyage...");
                    }
                    com.pa.lcr.lcp.storage.LocalDeliveryBackup.cleanupOldBackupsAsync(getApplicationContext(), 3,
                            (restoredC, keptC, deletedC, messagesC) -> runOnUiThread(() -> {
                                if (txtSupportRestoreStatus != null) {
                                    txtSupportRestoreStatus.setText(restored + " restaurée(s), "
                                            + skipped + " déjà présente(s), " + failed + " erreur(s) — nettoyage : "
                                            + keptC + " gardée(s), " + deletedC + " ancienne(s) SYNCED supprimée(s)");
                                }
                            }));
                }));
    }

    // ✅ FIX (6 août 2026, demande Paul — "peux-tu m'ajouter les couleurs
    // dans ?, au niveau de l'onglet Support") — le dialogue Lexique était en
    // texte brut, sans aucune indication visuelle de gravité. Coloré
    // maintenant avec la même logique que la liste Support (vert = simple,
    // rouge = critique), pour que le niveau saute aux yeux avant même de
    // lire le texte.
    private void showSupportLexiqueDialog() {
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();

        appendColored(sb, "NIVEAUX SUPPORT\n\n", 0xFF212121, true);

        appendColored(sb, "N1 — Chauffeur\n", 0xFF2E7D32, true);
        sb.append("  Résolution simple sur le terrain : rebrancher/reconnecter le BT ou USB, "
                + "redémarrer l'app, vérifier l'appairage. Pas besoin d'appeler le support.\n\n");

        appendColored(sb, "N2 — Support technique\n", 0xFFF9A825, true);
        sb.append("  Nécessite une vérification par le support (état du registre, config "
                + "Field Service, synchronisation Dataverse).\n\n");

        appendColored(sb, "N3 — Escalade développeur\n", 0xFFE65100, true);
        sb.append("  Comportement anormal qui dépasse le dépannage standard — probable "
                + "défaillance logicielle ou matérielle à investiguer.\n\n");

        appendColored(sb, "N4 — Critique / urgent développeur\n", 0xFFB71C1C, true);
        sb.append("  Cas grave (perte de données, blocage complet) nécessitant une "
                + "intervention immédiate.\n\n");

        appendColored(sb, "N/A", 0xFF757575, true);
        sb.append(" — Aucune règle de diagnostic ne matche pour ce ticket. Ne veut pas "
                + "dire qu'il n'y a pas de problème, juste qu'aucune des règles connues ne "
                + "l'a détecté automatiquement.\n\n");

        appendColored(sb, "N1/N2 (tendance)", 0xFF757575, true);
        sb.append(" — Aucune règle exacte ne matche, mais la couche "
                + "(Transport/API/UI) est clairement dominante dans les événements de ce "
                + "ticket. Suggestion basée sur cette tendance, PAS un diagnostic confirmé — "
                + "à valider manuellement. N/A reste affiché seulement si même la couche est "
                + "indéterminée (aucun signal exploitable).\n\n");

        sb.append("─────────────────────────────\n\n");
        appendColored(sb, "COUCHES PAR COMPLEXITÉ\n\n", 0xFF212121, true);

        appendColored(sb, "TRANSPORT (BT/USB/TCP/registre)\n", 0xFF1565C0, true);
        sb.append("  Le problème semble venir de la communication physique avec le registre "
                + "(Bluetooth, USB, TCP) ou du protocole LCP lui-même — pas de la logique "
                + "applicative. Signal : erreurs classées \"level\":\"TRANSPORT\", événements "
                + "event_where=LCP, ou trafic IO_TX/IO_RX du log du registre.\n\n");

        appendColored(sb, "API\n", 0xFF6A1B9A, true);
        sb.append("  Le problème semble venir des échanges API (Field Service Mobile ↔ APK, "
                + "ou appels REST internes) — pas du transport ni de l'interface.\n\n");

        appendColored(sb, "UI\n", 0xFF00838F, true);
        sb.append("  Le problème semble venir d'une action ou d'un affichage côté interface "
                + "utilisateur (boutons A/B/C, Continuer, Terminer, etc.).\n\n");

        appendColored(sb, "INDÉTERMINÉ\n", 0xFF757575, true);
        sb.append("  Pas assez de signal dans les logs disponibles pour trancher entre les "
                + "trois couches ci-dessus.\n\n");

        sb.append("⚠️ La couche est déterminée par vote majoritaire sur les logs présents — "
                + "c'est un point de départ pour aiguiller, pas un diagnostic définitif. Le "
                + "détail des comptes (Transport=X API=Y UI=Z) est toujours affiché pour "
                + "vérifier si le verdict est solide ou serré.");

        new android.app.AlertDialog.Builder(this)
                .setTitle("Lexique — Niveaux et couches de diagnostic")
                .setMessage(sb)
                .setPositiveButton("Fermer", null)
                .show();
    }

    /** Ajoute un segment de texte coloré (et optionnellement en gras) à un SpannableStringBuilder. */
    private void appendColored(android.text.SpannableStringBuilder sb, String text, int color, boolean bold) {
        int start = sb.length();
        sb.append(text);
        int end = sb.length();
        sb.setSpan(new android.text.style.ForegroundColorSpan(color), start, end,
                android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (bold) {
            sb.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, end,
                    android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }

    private void runSupportDiagnosis() {
        final String ticketFilter = (edtSupportTicketFilter != null)
                ? edtSupportTicketFilter.getText().toString().trim() : "";
        final String nodeFilter = (edtSupportNodeFilter != null)
                ? edtSupportNodeFilter.getText().toString().trim() : "";

        if (ticketFilter.isEmpty()) {
            if (txtSupportDiagnosis != null) {
                txtSupportDiagnosis.setVisibility(View.VISIBLE);
                txtSupportDiagnosis.setText("Entrez un ticket_no dans le filtre avant de diagnostiquer.");
            }
            return;
        }

        new Thread(() -> {
            java.util.List<com.pa.lcr.lcp.diagnostic.DiagnosticMatch> matches;
            try {
                com.pa.lcr.lcp.diagnostic.DiagnosticRuleEngine engine =
                        new com.pa.lcr.lcp.diagnostic.DiagnosticRuleEngine(getApplicationContext());
                matches = engine.evaluateForTicket(ticketFilter);
            } catch (Exception e) {
                matches = new java.util.ArrayList<>();
            }
            final java.util.List<com.pa.lcr.lcp.diagnostic.DiagnosticMatch> finalMatches = matches;

            // ✅ (demandé 31 juillet 2026) : triage sur TOUS les logs présents (v_diagnostic_events
            // + log_bus_event, pas seulement les règles qui matchent) — deux valeurs pour
            // aiguiller support/utilisateur :
            //   1. Niveau support : le pire (le plus élevé) parmi les règles qui matchent
            //   2. Couche par complexité : où le problème semble se situer (Transport/API/UI)
            String[] triage = computeSupportTriage(ticketFilter, nodeFilter, finalMatches);
            final String triageSupportLevel = triage[0];
            final String triageLayer = triage[1];
            final String triageDetail = triage[2];

            final StringBuilder sb = new StringBuilder();
            sb.append("▶ Niveau support suggéré : ").append(triageSupportLevel).append("\n");
            sb.append("▶ Couche probable : ").append(triageLayer).append("  (").append(triageDetail).append(")\n\n");

            if (finalMatches.isEmpty()) {
                sb.append("Aucune règle de diagnostic ne matche pour ce ticket.");
            } else {
                for (com.pa.lcr.lcp.diagnostic.DiagnosticMatch m : finalMatches) {
                    sb.append("• [").append(m.supportLevel).append(" — ").append(m.confidence).append("%] ")
                      .append(m.diagnostic);
                    if (m.recommendedAction != null && !m.recommendedAction.isEmpty()) {
                        sb.append("\n  → ").append(m.recommendedAction);
                    }
                    sb.append("\n");
                }
            }

            runOnUiThread(() -> {
                lastSupportMatches = finalMatches;
                if (txtSupportDiagnosis != null) {
                    txtSupportDiagnosis.setVisibility(View.VISIBLE);
                    txtSupportDiagnosis.setText(sb.toString().trim());
                }
                if (rowSupportIncident != null) {
                    rowSupportIncident.setVisibility(finalMatches.isEmpty() ? View.GONE : View.VISIBLE);
                }
                // ✅ FIX (7 août 2026, demande Paul — "je veux que tu ajoutes
                // une approche de résolution lorsqu'il y a une erreur selon
                // le niveau support apporté, affiché dans une fenêtre
                // dialogue") — recommendedAction existait déjà par règle,
                // mais restait noyé dans le texte en ligne de l'écran
                // Support. Affiché maintenant dans une vraie fenêtre
                // dialogue, colorée par niveau (même palette que le Lexique),
                // pour que l'approche de résolution soit le point central,
                // pas une ligne perdue parmi le reste.
                showDiagnosisResolutionDialog(triageSupportLevel, triageLayer, triageDetail, finalMatches);
            });
        }, "SupportDiagnosisLoader").start();
    }

    /** Couleur associée à un niveau support (N1=vert...N4=rouge), même palette que le Lexique. */
    private int colorForSupportLevel(String level) {
        if (level == null) return 0xFF757575;
        switch (level.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "N1": return 0xFF2E7D32; // vert
            case "N2": return 0xFFF9A825; // jaune/orange
            case "N3": return 0xFFE65100; // orange foncé
            case "N4": return 0xFFB71C1C; // rouge
            default:   return 0xFF757575; // gris — N/A ou inconnu
        }
    }

    /**
     * Fenêtre dialogue affichant l'approche de résolution suggérée pour le ticket
     * diagnostiqué, colorée par niveau support — voir demande Paul du 7 août 2026.
     */
    private void showDiagnosisResolutionDialog(String triageSupportLevel, String triageLayer,
            String triageDetail, java.util.List<com.pa.lcr.lcp.diagnostic.DiagnosticMatch> matches) {
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();

        int levelColor = colorForSupportLevel(triageSupportLevel);
        appendColored(sb, "Niveau support : " + triageSupportLevel + "\n", levelColor, true);
        sb.append("Couche probable : ").append(triageLayer).append("  (").append(triageDetail).append(")\n\n");

        if (matches == null || matches.isEmpty()) {
            appendColored(sb, "Aucune règle de diagnostic ne matche pour ce ticket.\n\n", 0xFF757575, false);
            sb.append("Ça ne veut pas dire qu'il n'y a pas de problème — juste qu'aucune règle "
                    + "connue ne l'a détecté automatiquement. Vérifie l'onglet Support pour le détail "
                    + "brut des événements.");
        } else {
            for (com.pa.lcr.lcp.diagnostic.DiagnosticMatch m : matches) {
                int mColor = colorForSupportLevel(m.supportLevel);
                appendColored(sb, "● [" + m.supportLevel + " — " + m.confidence + "%] ", mColor, true);
                sb.append(m.diagnostic).append("\n");
                if (m.recommendedAction != null && !m.recommendedAction.trim().isEmpty()) {
                    appendColored(sb, "  → Approche de résolution :\n", 0xFF212121, true);
                    sb.append("  ").append(m.recommendedAction.trim()).append("\n");
                } else {
                    appendColored(sb, "  → Aucune approche de résolution enregistrée pour cette règle.\n", 0xFF757575, false);
                }
                sb.append("\n");
            }
        }

        new android.app.AlertDialog.Builder(this)
                .setTitle("Diagnostic — Approche de résolution")
                .setMessage(sb)
                .setPositiveButton("Fermer", null)
                .show();
    }

    /**
     * Triage global (demandé 31 juillet 2026) : agrège TOUS les logs présents pour ce
     * ticket/node — v_diagnostic_events (event_where, level, data_json) et log_bus_event
     * (src) — et produit deux valeurs pour aiguiller support/utilisateur :
     *   [0] niveau support suggéré : le pire (le plus élevé) parmi les règles qui matchent
     *       (N1=chauffeur, N2=support, N3/N4=escalade dev). "N/A" si aucune règle ne matche.
     *   [1] couche probable : TRANSPORT / API / UI / INDÉTERMINÉ — dérivée par vote majoritaire
     *       sur les signaux disponibles (pas une science exacte, un point de départ pour aiguiller).
     *   [2] détail des comptes par couche, pour transparence (pas juste un verdict opaque).
     * Doit être appelée depuis un thread d'arrière-plan.
     */
    private String[] computeSupportTriage(String ticketFilter, String nodeFilter,
                                           java.util.List<com.pa.lcr.lcp.diagnostic.DiagnosticMatch> matches) {
        // ✅ (refactor 31 juillet 2026) — délègue au moteur partagé SupportTriageEngine, pour
        // que l'onglet Support (ici) et l'API HTTP exposent EXACTEMENT la même logique de
        // triage, plutôt que deux implémentations qui pourraient diverger avec le temps.
        com.pa.lcr.lcp.diagnostic.SupportTriageEngine.TriageResult r =
                com.pa.lcr.lcp.diagnostic.SupportTriageEngine.computeTriage(
                        getApplicationContext(), ticketFilter, nodeFilter, matches);
        String detail = "Transport=" + r.transportCount + " API=" + r.apiCount
                + " UI=" + r.uiCount + " Indéterminé=" + r.indetermineCount;
        return new String[]{r.supportLevel, r.layer, detail};
    }

    // (severityOfSupportLevel supprimée — logique maintenant dans SupportTriageEngine, partagée avec l'API)

    // =========================================================
    // Boucle de rétroaction (Phase 3 — 27 juillet 2026)
    // Enregistre chaque diagnostic actuellement affiché dans incident_history.
    // Upsert géré par IncidentHistoryStore (incrémente occurrence_count si déjà vu).
    // =========================================================
    private void recordSupportIncidents() {
        final java.util.List<com.pa.lcr.lcp.diagnostic.DiagnosticMatch> matches = lastSupportMatches;
        if (matches == null || matches.isEmpty()) return;

        final String ticketFilter = (edtSupportTicketFilter != null)
                ? edtSupportTicketFilter.getText().toString().trim() : "";
        final String serialFilter = (edtSupportSerialFilter != null)
                ? edtSupportSerialFilter.getText().toString().trim() : "";
        final String validatedBy = (edtSupportValidatedBy != null)
                ? edtSupportValidatedBy.getText().toString().trim() : "";

        new Thread(() -> {
            try {
                com.pa.lcr.lcp.storage.IncidentHistoryStore store =
                        new com.pa.lcr.lcp.storage.IncidentHistoryStore(getApplicationContext());
                for (com.pa.lcr.lcp.diagnostic.DiagnosticMatch m : matches) {
                    store.recordIncident(m.ruleId, serialFilter.isEmpty() ? null : serialFilter,
                            ticketFilter.isEmpty() ? null : ticketFilter, m.diagnostic, null, null, null,
                            validatedBy.isEmpty() ? null : validatedBy);
                }
            } catch (Exception ignored) {
                // Best-effort — un incident non enregistré ne doit jamais bloquer l'utilisateur.
            }
            runOnUiThread(() -> toast("Incident(s) enregistré(s) dans l'historique."));
        }, "IncidentHistoryWriter").start();
    }

    /**
     * Adapter simple 2 lignes (header + detail) pour la liste Support.
     */
    private static final class SupportEventAdapter extends ArrayAdapter<String> {
        private final java.util.List<String> details;
        private final java.util.List<String> levels;
        private final java.util.Set<Integer> selectedPositions;

        SupportEventAdapter(android.content.Context ctx, java.util.List<String> headers,
                             java.util.List<String> details, java.util.List<String> levels,
                             java.util.Set<Integer> selectedPositions) {
            super(ctx, R.layout.row_support_event, R.id.txtRowHeader, headers);
            this.details = details;
            this.levels = levels;
            this.selectedPositions = selectedPositions;
        }

        @Override
        public View getView(int position, View convertView, android.view.ViewGroup parent) {
            View row = super.getView(position, convertView, parent);
            TextView txtDetail = row.findViewById(R.id.txtRowDetail);
            if (txtDetail != null && position < details.size()) {
                txtDetail.setText(details.get(position));
            }
            // ✅ FIX (6 août 2026, demande Paul — "je veux vraiment voir de
            // manière évidente que s'il y a une erreur je veux un affichage
            // couleur... le niveau de support à faire interagir") — code
            // couleur par niveau, sur toute la ligne (fond) ET le texte de
            // l'en-tête, pour que ce soit visible d'un coup d'œil, pas juste
            // lisible en cherchant le mot "ERR" dans le texte.
            String level = (position < levels.size()) ? levels.get(position) : "INFO";
            TextView txtHeader = row.findViewById(R.id.txtRowHeader);
            int bgColor;
            int headerColor;
            switch (level == null ? "INFO" : level) {
                case "ERROR":
                    bgColor = 0x33F44336;      // rouge translucide
                    headerColor = 0xFFB71C1C;  // rouge foncé
                    break;
                case "WARN":
                    bgColor = 0x33FF9800;      // orange translucide
                    headerColor = 0xFFE65100;  // orange foncé
                    break;
                // ✅ FIX (7 août 2026, demande Paul — "voir de manière
                // évidente les connexions et déconnexions") — couleurs
                // dédiées, distinctes des ERROR/WARN, pour repérer ces
                // transitions d'un coup d'œil dans la liste.
                case "CONNECT":
                    bgColor = 0x334CAF50;      // vert translucide
                    headerColor = 0xFF2E7D32;  // vert foncé
                    break;
                case "DISCONNECT":
                    bgColor = 0x33607D8B;      // bleu-gris translucide
                    headerColor = 0xFF37474F;  // bleu-gris foncé
                    break;
                // ✅ AJOUTÉ (10 août 2026, demande Paul — "grosse évidence
                // que c'est un test") — violet vif, ne ressemble à aucune
                // autre couleur déjà utilisée, pour qu'un test manuel ne
                // soit jamais confondu avec un vrai événement de livraison.
                case "TEST":
                    bgColor = 0x668E24AA;      // violet vif, bien plus opaque que les autres
                    headerColor = 0xFF4A148C;  // violet très foncé
                    break;
                default:
                    bgColor = 0x00000000;
                    headerColor = 0xFF212121;  // gris foncé standard
                    break;
            }
            if (selectedPositions.contains(position)) {
                // ✅ (ajouté 3 août 2026) — surlignage de sélection garde priorité visuelle
                row.setBackgroundColor(0x334CAF50);
            } else {
                row.setBackgroundColor(bgColor);
            }
            if (txtHeader != null) txtHeader.setTextColor(headerColor);
            return row;
        }
    }

    // =========================
// Register tabs helpers (multi-media)
// =========================

    public static String mediaShortFromTransportKey(String transportKey) {
        if (transportKey == null) return "—";
        String k = transportKey.trim().toUpperCase(java.util.Locale.ROOT);
        if (k.startsWith("BT:")) return "BT";
        if (k.startsWith("USB")) return "USB";
        if (k.startsWith("TCP:")) return "TCP";
        if (k.contains("BT")) return "BT";
        if (k.contains("USB")) return "USB";
        if (k.contains("TCP")) return "TCP";
        return "—";
    }

    private static String safeSerial(String serialId) {
        if (serialId == null) return "";
        return serialId.trim();
    }

    private static String serialShort(String serialId) {
        String s = safeSerial(serialId);
        if (s.isEmpty()) return "—";
        if (s.length() <= 6) return s;
        return s.substring(Math.max(0, s.length() - 6));
    }

    public static String tabKeyOf(String mediaShort, int node, String serialId) {
        String m = (mediaShort == null || mediaShort.trim().isEmpty()) ? "—" : mediaShort.trim();
                return m + ":" + node + ":" + safeSerial(serialId);
    }

    private static String regKeyOf(int node, String serialId) {
        return (node & 0xFF) + "#" + safeSerial(serialId);
    }

    private String tabLabelOf(String mediaShort, int node, String serialId) {
        return tabLabelOf(mediaShort, node, serialId, false);
    }

    private String tabLabelOf(String mediaShort, int node, String serialId, boolean isLc3) {
        String m = (mediaShort == null || mediaShort.trim().isEmpty()) ? "—" : mediaShort.trim();
        String badge = isLc3 ? "[LC3] " : "[LCR-II] ";
        return m + " - " + badge + serialShort(serialId) + " - " + node;
    }

    private boolean isTransportReady(String transportKey) {
        try {
            if (mediaTransportManager == null) return false;
            if (transportKey == null || transportKey.trim().isEmpty()) return false;
            // getByKey retourne null si DISCONNECTED ou ERROR
            TransportIo io = mediaTransportManager.getByKey(transportKey.trim());
            return io != null && io.isOpen();
        } catch (Exception e) {
            return false;
        }
    }

    private void persistTabMediaStatusForApi(TabSpec spec, boolean ready, String media) {
        try {
            if (deliveryStore == null || spec == null) return;
            String serial = safeSerial(spec.serialId);
            if (serial.isEmpty()) return;

            String ticketKey = "TAB-" + (spec.node & 0xFF);
            JSONObject data = new JSONObject();
            data.put("event_type", "TAB_MEDIA_STATUS");
            data.put("state", ready ? "READY" : "OFF");
            data.put("media", media);
            data.put("transport_key", spec.transportKey);
            data.put("node", (spec.node & 0xFF));
            data.put("serial_id", serial);
            data.put("ts_ms", System.currentTimeMillis());

            deliveryStore.upsertSummaryAsync(serial, ticketKey, null,
                    ready ? "TAB_READY" : "TAB_OFF",
                    DeliveryLogStore.SOURCE_UI, null, null, null);

            final String tk = ticketKey;
            deliveryStore.openAttemptAsync(serial, tk, DeliveryLogStore.SOURCE_UI, null, attemptId -> {
                deliveryStore.addEventAsync(attemptId, DeliveryLogStore.LEVEL_INFO,
                        "TAB_MEDIA_STATUS",
                        "Tab media status",
                        data.toString());
                deliveryStore.closeAttemptAsync(attemptId, "DONE", data.toString(), null);
            });
        } catch (Exception ignored) {}
    }

    // ✅ AJOUTÉ (14 août 2026, demande Paul — "faire un reset média dans le
    // cas que transport est en mode zombie afin de reconnecter dessus") —
    // dispatcher générique de reset selon le type de transport. Réutilise
    // les mécanismes de nettoyage déjà existants (resetUsbState pour USB,
    // MediaTransportManager.onBtDisconnected/onTcpDisconnected pour BT/TCP)
    // — pas de nouvelle logique de fermeture de socket, juste le bon
    // déclencheur selon le préfixe de la clé de transport.
    // ✅ AJOUTÉ (14 août 2026) — cooldown par transport pour éviter de
    // réinitialiser en boucle un même transport zombie à chaque
    // rafraîchissement (refreshOneTabMediaStatus peut être appelée souvent).
    private final java.util.Map<String, Long> zombieResetCooldown = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long ZOMBIE_RESET_COOLDOWN_MS = 20_000;

    private void resetZombieTransport(String transportKey, String reason) {
        if (transportKey == null || transportKey.isEmpty()) return;
        long now = System.currentTimeMillis();
        Long last = zombieResetCooldown.get(transportKey);
        if (last != null && (now - last) < ZOMBIE_RESET_COOLDOWN_MS) return;
        zombieResetCooldown.put(transportKey, now);
        android.util.Log.w("MainActivity", "resetZombieTransport: " + transportKey + " — " + reason);
        try { com.pa.lcr.lcp.log.LogBus.ui(0, "[MEDIA][RESET-ZOMBIE] " + transportKey + " — " + reason); } catch (Exception ignored) {}
        try {
            if (transportKey.startsWith("USB")) {
                resetUsbState("ZOMBIE:" + reason);
            } else if (transportKey.startsWith("BT:")) {
                String mac = transportKey.substring(3);
                mediaTransportManager.onBtDisconnected(mac, "ZOMBIE:" + reason);
            } else if (transportKey.startsWith("TCP:")) {
                String[] parts = transportKey.substring(4).split(":");
                if (parts.length == 2) {
                    mediaTransportManager.onTcpDisconnected(parts[0], Integer.parseInt(parts[1]), "ZOMBIE:" + reason);
                }
            }
        } catch (Exception e) {
            android.util.Log.w("MainActivity", "resetZombieTransport: échec — " + e.getMessage());
        }
    }

    private void refreshOneTabMediaStatus(String tabKey) {
        if (tabKey == null) return;
        TabSpec spec = tabsByKey.get(tabKey);
        if (spec == null) return;

        boolean ready = isTransportReady(spec.transportKey);
        String media = mediaShortFromTransportKey(spec.transportKey);
        String mediaLabel = ready ? media : (media + "(OFF)");

        // ✅ Format: BT(OFF) - [LC3] 123456 - 250
        updateRegisterTabLabel(tabKey, tabLabelOf(mediaLabel, spec.node, spec.serialId, spec.isLc3) + (spec.qtySuffix != null ? spec.qtySuffix : ""));

        // ✅ FIX (7 août 2026, demande Paul — "avec le bouton refresh à
        // gauche du tab on pourra suivre s'il y a une perte de connexion
        // avec le registre") — teinte de l'icône reflète l'état réel de
        // connexion, pas juste un bouton statique. Vert = transport
        // physiquement ouvert ET registre qui répond (DeliveryController
        // pas DISCONNECTED). Rouge = perte de connexion, peu importe si
        // c'est le transport (BT/USB coupé) ou le registre lui-même qui ne
        // répond plus alors que le transport reste ouvert.
        boolean registreOk = ready;
        try {
            com.pa.lcr.lcp.DeliveryController dc = com.pa.lcr.lcp.RegisterSessionManager
                    .get(this).getController(spec.transportKey, spec.node);
            if (dc != null && dc.getState() == com.pa.lcr.lcp.DeliveryState.DISCONNECTED) {
                registreOk = false;
            }
        } catch (Exception ignored) {}
        updateTabRefreshIconTint(tabKey, registreOk);

        // ✅ AJOUTÉ (14 août 2026, demande Paul — "reset média en mode
        // zombie") — signature exacte du zombie : le transport se dit
        // "ready" (le port/socket existe encore, isTransportReady()==true)
        // MAIS le registre ne répond plus (DISCONNECTED). C'est précisément
        // le cas du "port périmé" déjà documenté ailleurs (5 août,
        // api_openPingUsb) — une référence en mémoire qui survit à une
        // connexion réellement morte. Reset immédiat pour libérer la
        // référence et permettre une vraie reconnexion au prochain essai —
        // sans ça, tout nouvel essai réutiliserait aveuglément la même
        // référence morte.
        if (ready && !registreOk) {
            resetZombieTransport(spec.transportKey, "ready=true mais registre DISCONNECTED (tabKey=" + tabKey + ")");
        }

        try {
            Fragment f = getSupportFragmentManager().findFragmentByTag("regtab_" + tabKey);
            if (f instanceof RegisterTabFragment) {
                ((RegisterTabFragment) f).onTabMediaStatusChanged(ready, media);
            }
        } catch (Exception ignored) {}

        persistTabMediaStatusForApi(spec, ready, media);
    }

    /** ✅ AJOUTÉ (7 août 2026, demande Paul) — teinte l'icône de rafraîchissement
     *  d'un tab selon l'état réel de connexion : vert = OK, rouge = perte de
     *  connexion (transport fermé OU registre qui ne répond plus). */
    private void updateTabRefreshIconTint(String tabKey, boolean healthy) {
        try {
            if (tabRegisters == null) return;
            for (int i = 0; i < tabRegisters.getTabCount(); i++) {
                TabLayout.Tab t = tabRegisters.getTabAt(i);
                if (t == null) continue;
                Object tag = t.getTag();
                if (!(tag instanceof String) || !tabKey.equals(tag)) continue;
                View custom = t.getCustomView();
                if (custom == null) return;
                ImageView img = custom.findViewById(R.id.imgTabRefresh);
                if (img == null) return;
                img.setColorFilter(healthy ? 0xFF2E7D32 : 0xFFB71C1C); // vert / rouge
                return;
            }
        } catch (Exception ignored) {}
    }

    public void refreshAllTabsMediaStatus() {
        try {
            ArrayList<String> keys;
            synchronized (tabsByKey) { keys = new ArrayList<>(tabsByKey.keySet()); }
            for (String k : keys) refreshOneTabMediaStatus(k);
        } catch (Exception ignored) {}
    }


    /**
     * Legacy: créer un TAB "unknown serial" (avant scan) — pas de regKey mapping.
     */
    private void ensureRegisterTab(int node, int from, boolean focus) {
        if (node < 1 || node > 250) {
            logUi(null, "TAB registre: node invalide: " + node);
            return;
        }
        if (from < 0 || from > 255) from = 255;

        String tabKey = tabKeyOf("—", node, "");
        if (!tabsByKey.containsKey(tabKey)) {
            TabSpec spec = new TabSpec(tabKey, "—", null, node, from, "");
            tabsByKey.put(tabKey, spec);
            addRegisterTabUi(spec);
            logUi(null, "TAB registre ajouté (unknown): " + node);
        } else {
            logUi(null, "TAB registre déjà présent (unknown): " + node + " (focus)");
        }

        if (focus) {
            selectRegisterTabByKey(tabKey);
            showRegisterFragmentByKey(tabKey);
        } else if (currentTabKey == null) {
            selectRegisterTabByKey(tabKey);
            showRegisterFragmentByKey(tabKey);
        }
    }

    /**
     * Upsert issu d'un scan (serial connu).
     * Règle: clear ciblé A1 si même (node,serial) apparaît sur un autre média.
     */
    public void upsertRegisterTabFromScan(String transportKey, int node, int from, String serialId, boolean focus) {
        upsertRegisterTabFromScan(transportKey, node, from, serialId, focus, resolveIsLc3(transportKey, node));
    }

    // ✅ Point d'entrée UNIQUE pour déterminer si un registre est LC3, avant
    // de créer/mettre à jour un onglet. Remplace les vérifications dupliquées
    // qui existaient séparément dans DeepLinkHandler, RegisterConnectionHelper
    // et l'ancienne version de cette méthode (qui devinait via un onglet
    // existant — toujours faux pour un premier onglet créé sur un LC3).
    //
    // Ordre de résolution :
    //   1) DeliveryController.getLink() — source de vérité si une session
    //      est déjà active pour ce (transportKey, node).
    //   2) Onglet existant (repli) — utile si un onglet a déjà été créé
    //      correctement avant qu'une session ne soit (re)créée.
    public boolean resolveIsLc3(String transportKey, int node) {
        try {
            com.pa.lcr.lcp.DeliveryController dc =
                    com.pa.lcr.lcp.RegisterSessionManager.get(this).getController(transportKey, node);
            if (dc != null && dc.getLink() instanceof com.pa.lcr.lcp.Lc3Link) return true;
            if (dc != null) return false; // session existe et n'est PAS Lc3Link → LCR-II confirmé
        } catch (Exception ignored) {}

        try {
            String mediaShort = mediaShortFromTransportKey(transportKey);
            // on ne connaît pas encore le serial ici pour un tabKey exact —
            // on cherche par (média, node) parmi les onglets existants.
            synchronized (tabsByKey) {
                for (TabSpec spec : tabsByKey.values()) {
                    if (spec != null && spec.node == node
                            && transportKey.equalsIgnoreCase(spec.transportKey)) {
                        return spec.isLc3;
                    }
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    // ✅ Nouvelle étape de résolution (demandée) : AVANT de sonder quoi que ce
    // soit (transport/onglet/registre), valider si le node+#série demandés
    // sont déjà ce qui tourne sur le MÉDIA ACTUELLEMENT ACTIF. Si oui →
    // réutilisation immédiate, aucun scan/sondage d'un autre média nécessaire.
    // Si non → retourne null, laissant le flux normal (resolveOrCreateForNode
    // / auto-connect) chercher ailleurs.
    //
    // C'est ce qui évite de sonder un TCP-LC3 déjà connecté quand la
    // livraison en cours cible en réalité un tout autre registre BT.
    public String resolveIfActiveMatches(int node, String serialId) {
        if (serialId == null || serialId.trim().isEmpty()) return null;
        try {
            // ✅ FIX (4 août 2026, demande Paul — "on est supposé trouver le
            // média pour un registre, on trouve des médias, mais le média
            // réel est mis à OFF, ça n'a pas de sens") — RÉPONSE : ce check
            // ne validait QUE mediaTransportManager.getActiveKey(), un état
            // "actif" purement EN MÉMOIRE (sert seulement à l'exclusivité
            // entre transports), jamais persisté — remis à zéro à CHAQUE
            // redémarrage du processus (Android tue l'app en arrière-plan
            // très régulièrement, confirmé dans tous les logs analysés
            // aujourd'hui). Le port USB, lui, physiquement, n'a pas bougé.
            // Corrigé : on cherche maintenant le tab par node+#série d'abord,
            // puis on vérifie l'état RÉEL de SON transport pinné
            // (io.isOpen()) — peu importe ce que "actif" dit en mémoire — et
            // on l'active nous-mêmes s'il est physiquement prêt mais pas
            // encore marqué actif.
            // ✅ FIX (6 août 2026, concurrence) — copie défensive plutôt que
            // synchronized() autour de toute la boucle : le corps fait des
            // appels potentiellement lents (activateExclusive, getOrCreate)
            // qu'on ne veut pas exécuter en tenant le verrou de tabsByKey.
            java.util.List<TabSpec> specsSnapshot;
            synchronized (tabsByKey) { specsSnapshot = new ArrayList<>(tabsByKey.values()); }
            // ✅ FIX CRITIQUE (12 août 2026, demande Paul — "corrige-moi les 4
            // trous", trou #1 : jamais de correspondance sur une 2e livraison,
            // confirmé sur un vrai test à deux livraisons) — trouvé : tabsByKey
            // est un champ D'INSTANCE pur, en mémoire seulement, aucune
            // persistance. Si MainActivity se fait recréer entre deux
            // livraisons (confirmé aujourd'hui dans un autre log —
            // "Destroying surface... Remove Window" juste après une fin de
            // livraison, comportement Android normal en arrière-plan), cette
            // carte redevient VIDE dans la nouvelle instance.
            // RegisterSessionManager, lui, est un singleton lié au contexte
            // applicatif — il survit à cette recréation. Repli : si aucune
            // correspondance dans tabsByKey, vérifier directement une vraie
            // session vivante par #série+node (findLiveControllerByNodeAndSerial,
            // ajoutée plus tôt aujourd'hui pour la même raison de fond).
            boolean trouveDansTabs = false;
            for (TabSpec s0 : specsSnapshot) {
                if (s0 != null && s0.node == node && s0.serialId != null
                        && serialId.trim().equalsIgnoreCase(s0.serialId.trim())) {
                    trouveDansTabs = true; break;
                }
            }
            if (!trouveDansTabs) {
                try {
                    com.pa.lcr.lcp.DeliveryController dcSurvivant =
                        com.pa.lcr.lcp.RegisterSessionManager.get(this)
                            .findLiveControllerByNodeAndSerial(node, serialId);
                    if (dcSurvivant != null) {
                        String tkSurvivant = com.pa.lcr.lcp.RegisterSessionManager.get(this)
                            .findTransportKeyForController(dcSurvivant);
                        if (tkSurvivant != null && !tkSurvivant.trim().isEmpty()) {
                            TransportIo ioSurvivant = (mediaTransportManager != null)
                                ? mediaTransportManager.getByKey(tkSurvivant) : null;
                            boolean ouvert = false;
                            try { ouvert = (ioSurvivant != null && ioSurvivant.isOpen()); } catch (Exception ignoredO) {}
                            if (ouvert) {
                                android.util.Log.i("MainActivity", "resolveIfActiveMatches: session survivante "
                                    + "trouvée (tabsByKey vide — probable recréation d'Activity) pour node=" + node
                                    + " serial=" + serialId + " sur " + tkSurvivant);
                                try {
                                    upsertRegisterTabFromScan(tkSurvivant, node, 255, serialId, true, false);
                                } catch (Exception ignoredU) {}
                                return tkSurvivant;
                            }
                        }
                    }
                } catch (Exception ignoredS) {}
            }
            for (TabSpec spec : specsSnapshot) {
                if (spec == null) continue;
                if (spec.node != node) continue;
                if (spec.serialId == null) continue;
                if (!serialId.trim().equalsIgnoreCase(spec.serialId.trim())) continue;
                if (spec.transportKey == null || spec.transportKey.trim().isEmpty()) continue;

                String candidateKey = spec.transportKey.trim();
                TransportIo io = (mediaTransportManager != null) ? mediaTransportManager.getByKey(candidateKey) : null;
                boolean reallyOpen = false;
                try { reallyOpen = (io != null && io.isOpen()); } catch (Exception ignored2) {}
                if (!reallyOpen) {
                    android.util.Log.i("MainActivity", "resolveIfActiveMatches: tab trouvé pour node=" + node
                        + " serial=" + serialId + " sur " + candidateKey + " mais transport réellement fermé — laisser chercher ailleurs");
                    continue;
                }

                // Le port est réellement ouvert — s'assurer qu'il est bien marqué actif
                // (pas de vol d'exclusivité si une livraison tourne ailleurs — même garde
                // que partout dans l'app).
                String activeKeyNow = (mediaTransportManager != null) ? mediaTransportManager.getActiveKey() : null;
                if (activeKeyNow == null || !activeKeyNow.equalsIgnoreCase(candidateKey)) {
                    if (!isTransportSwitchSafe(candidateKey, "RESOLVE_IF_ACTIVE_MATCHES")) {
                        android.util.Log.i("MainActivity", "resolveIfActiveMatches: " + candidateKey
                            + " physiquement ouvert mais livraison active ailleurs — laisser chercher ailleurs");
                        continue;
                    }
                    try { mediaTransportManager.activateExclusive(candidateKey, "RESOLVE_IF_ACTIVE_MATCHES"); } catch (Exception ignored2) {}
                }

                // Confirmer qu'une session vivante existe bien pour ce couple
                com.pa.lcr.lcp.DeliveryController dc =
                        com.pa.lcr.lcp.RegisterSessionManager.get(this).getController(candidateKey, node);
                if (dc == null) {
                    // ✅ Transport physiquement ouvert mais pas encore de session — la
                    // créer maintenant plutôt que d'abandonner : c'est exactement le
                    // cas "même série, même node, même USB, juste le processus a
                    // redémarré" que ce fix vise.
                    try { dc = com.pa.lcr.lcp.RegisterSessionManager.get(this).getOrCreate(candidateKey, node, 255, io); } catch (Exception ignored2) {}
                    if (dc == null) {
                        android.util.Log.i("MainActivity", "resolveIfActiveMatches: " + candidateKey
                            + " ouvert mais session non créable — abandon, laisser chercher un autre média");
                        continue;
                    }
                }
                // ✅ FIX : ne pas se contenter que la session EXISTE — vérifier
                // qu'elle est réellement CONNECTED. Sinon, laisser le flux normal
                // (resolveOrCreateForNode / auto-connect) chercher un autre média,
                // au lieu de lancer la livraison sur un registre pas prêt.
                if (dc.getState() != com.pa.lcr.lcp.DeliveryState.CONNECTED) {
                    android.util.Log.i("MainActivity", "resolveIfActiveMatches: média " + candidateKey
                            + " trouvé mais état=" + dc.getState() + " (pas CONNECTED) — chercher un autre média");
                    continue;
                }
                android.util.Log.i("MainActivity", "resolveIfActiveMatches: " + candidateKey
                        + " réellement ouvert ET CONNECTED (node=" + node + " serial=" + serialId + ") — réutilisation directe");
                return candidateKey;
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ✅ Rendu public : DeepLinkHandler et RegisterConnectionHelper doivent
    // pouvoir passer isLc3 explicitement (vrai type de Link connu via
    // DeliveryController.getLink()), plutôt que de passer par la version à
    // 5 arguments qui devine isLc3 depuis un onglet existant — toujours
    // faux pour un premier onglet créé sur un registre LC3.
    public void upsertRegisterTabFromScan(String transportKey, int node, int from, String serialId, boolean focus, boolean isLc3) {
        // ✅ Log d'entrée AVEC pile d'appel — pour identifier, une fois pour
        // toutes, QUI appelle cette méthode avec quelles données. Le log de
        // migration seul ne suffisait pas : il ne se déclenche que la 2e fois
        // (quand un ancien tab existe déjà) — jamais lors de la toute première
        // création, qui est justement le moment qu'on n'arrivait pas à tracer.
        android.util.Log.i("MainActivity", "upsertRegisterTabFromScan: APPEL transportKey=" + transportKey
                + " node=" + node + " serial=" + serialId + " isLc3=" + isLc3 + " focus=" + focus
                + "\n" + android.util.Log.getStackTraceString(new Exception("stacktrace-only")));
        if (node < 1 || (!isLc3 && node > 250)) return;
        if (from < 0 || from > 255) from = 255;
        String mediaShort = mediaShortFromTransportKey(transportKey);
        String serial = safeSerial(serialId);
        if (serial.isEmpty()) return;

        // ✅ FIX CRITIQUE (7 août 2026, demande Paul — "on dirait qu'ils
        // sont doublés" — la fuite de listener onDestroyView était déjà
        // corrigée, donc une DEUXIÈME source distincte) — trouvé :
        // FragmentTransaction.commitAllowingStateLoss() est ASYNCHRONE (mis
        // en file, pas exécuté immédiatement). Si cette méthode est
        // appelée deux fois très rapprochées pour le MÊME tab (ex. pendant
        // les cycles syncTabs/migration qu'on a vus dans les logs — parfois
        // plusieurs "TAB registre ajouté" en quelques ms), la DEUXIÈME
        // exécution peut voir "existing" comme s'il n'existait pas encore
        // (la 1ère transaction n'a pas fini de s'exécuter) — créant DEUX
        // fragments réellement distincts pour le même tab, chacun attachant
        // son propre listener. Anti-rebond : ignore un appel pour le même
        // tabKey qui arrive à moins de 200ms du précédent.
        String debounceKey = tabKeyOf(mediaShort, node, serial);
        long nowDebounce = System.currentTimeMillis();
        Long lastCall = upsertTabDebounceMap.get(debounceKey);
        if (lastCall != null && (nowDebounce - lastCall) < 200) {
            android.util.Log.w("MainActivity", "upsertRegisterTabFromScan: appel rapproché ignoré "
                + "(anti-rebond) pour " + debounceKey + " — " + (nowDebounce - lastCall) + "ms depuis le précédent");
            return;
        }
        upsertTabDebounceMap.put(debounceKey, nowDebounce);

        // ✅ AJOUTÉ (9 sept 2026, demande Paul — "la livraison ne doit
        // jamais dépendre du type de transport... s'il y a un ticket sur
        // running_flowing il doit continuer sur un autre transport") —
        // trouvé : rien ne reliait "même registre physique" entre deux
        // transports différents — chaque transport avait sa propre
        // session complètement séparée. Dès qu'un #série connu est
        // identifié ici, peu importe le transport (USB/BT/TCP), vérifie
        // s'il existe une livraison RUNNING_FLOWING non résolue pour CE
        // #série précis, même si elle a été armée sur un AUTRE transport
        // — réutilise getRunningFlowingSafetyNet() déjà existant (déjà
        // conçu pour chercher par #série seul), et le pont de reprise
        // déjà construit ce matin (reprendreLivraisonEnAttente()). La
        // livraison suit maintenant le registre, pas le fil qui le relie
        // à la tablette à ce moment précis.
        try {
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbCrossTransport =
                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(this);
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow rowCrossTransport;
            try {
                rowCrossTransport = dbCrossTransport.getRunningFlowingSafetyNet(null, serial);
            } finally {
                try { dbCrossTransport.close(); } catch (Exception ignored) {}
            }
            if (rowCrossTransport != null && rowCrossTransport.jobId != null && !rowCrossTransport.jobId.isEmpty()
                    && rowCrossTransport.lcrnode == node) {
                android.util.Log.i("MainActivity", "upsertRegisterTabFromScan: livraison RUNNING_FLOWING non résolue trouvée "
                    + "pour #série=" + serial + " (jobId=" + rowCrossTransport.jobId + ", wo=" + rowCrossTransport.woNum
                    + ") — reprise sur le nouveau transport=" + transportKey);
                try {
                    com.pa.lcr.lcp.storage.ActiveDeliveryStore adsCrossTransport = new com.pa.lcr.lcp.storage.ActiveDeliveryStore(this);
                    adsCrossTransport.save(rowCrossTransport.woNum, rowCrossTransport.woIdGuid, rowCrossTransport.jobId,
                        (transportKey != null && transportKey.startsWith("BT:") ? transportKey.substring(3) : transportKey), node, serial, rowCrossTransport.produitNo, rowCrossTransport.presetL, "STARTED");
                } catch (Exception eSaveCrossTransport) {
                    android.util.Log.w("MainActivity", "upsertRegisterTabFromScan: sauvegarde ActiveDeliveryStore (reprise cross-transport) ERR: " + eSaveCrossTransport.getMessage());
                }
                if (deepLinkHandler != null) {
                    deepLinkHandler.reprendreLivraisonEnAttente(rowCrossTransport.jobId, node, rowCrossTransport.woNum,
                        rowCrossTransport.woIdGuid, serial, transportKey);
                }
            }
        } catch (Exception eCrossTransport) {
            android.util.Log.w("MainActivity", "upsertRegisterTabFromScan: vérification reprise cross-transport ERR (non-bloquant): " + eCrossTransport.getMessage());
        }

        // 1) retirer les tabs legacy (serial vide) dès qu'on trouve au moins un registre
        removeAllUnknownSerialTabsBestEffort();

        // 2) clear ciblé si migration (même node+serial+type, média différent)
        // ✅ FIX : migration réelle UNIQUEMENT si l'ancien transport n'est plus
        // joignable. Avant ce correctif, deux registres INDÉPENDANTS partageant
        // par coïncidence le même (node, serial, type) sur deux médias
        // différents pouvaient s'écraser l'un l'autre — alors qu'ils doivent
        // pouvoir coexister connectés simultanément (voir onConfigureMediaActivated).
        // ✅ FIX : plus de suffixe ":lc3"/":lcr" dans regKey — même #série + même
        // node = MÊME registre physique, peu importe le type détecté (correct
        // ou mal détecté) lors d'une tentative précédente. Avant ce correctif,
        // un ancien tab mal typé (ex: isLc3=true par erreur) utilisait un regKey
        // différent ("...:lc3" vs "...:lcr"), donc n'était JAMAIS trouvé lors de
        // la recherche du "vieux tab à migrer" — les deux persistaient.
        String regKey = regKeyOf(node, serial);
        String newTabKey = tabKeyOf(mediaShort, node, serial);
        String oldTabKey = regKeyToTabKey.get(regKey);
        if (oldTabKey != null && !oldTabKey.equals(newTabKey)) {
            TabSpec oldSpec = tabsByKey.get(oldTabKey);
            android.util.Log.i("MainActivity", "upsertRegisterTabFromScan: regKey=" + regKey
                    + " oldTabKey=" + oldTabKey + " newTabKey=" + newTabKey
                    + " oldSpec.isLc3=" + (oldSpec != null ? oldSpec.isLc3 : "null") + " isLc3=" + isLc3);
            if (oldSpec != null) {
                // ✅ RÈGLE SIMPLE (demandée) : même #série + même node = on
                // reprend, on supprime l'ancien onglet et on applique le nouveau
                // média — sans AUCUNE condition, ni sur le transport ni sur
                // isLc3. Avant ce correctif, si un ancien tab avait été créé
                // avec un isLc3 incorrect (ex: faux-positif LC3 sur un LCR-II
                // réel), la migration ne se déclenchait JAMAIS puisqu'elle
                // exigeait oldSpec.isLc3 == isLc3 — les deux onglets
                // persistaient indéfiniment côte à côte pour LE MÊME registre.
                android.util.Log.i("MainActivity", "upsertRegisterTabFromScan: MIGRATION — suppression de " + oldTabKey);
                // ✅ AJOUTÉ (21 août 2026, demande Paul — "dans la condition
                // du même #série et node mais changement de transport
                // provoquer un genre de refresh au registre en demandant
                // une reconnexion") — trouvé par log réel : la migration
                // basculait le tab dès que le port s'ouvre AU NIVEAU
                // SYSTÈME (ex: "USB Open/Ping: OK"), sans jamais confirmer
                // que le registre RÉPOND VRAIMENT sur ce nouveau transport.
                // Résultat observé : le registre a besoin d'un court délai
                // pour basculer en interne (BT → USB), et la première vraie
                // lecture LCP échouait en timeout juste après la migration.
                // Correctif : quelques tentatives de lecture légère
                // (requestStatus) sur le NOUVEAU transport, avec pause
                // entre chacune, AVANT de compléter la migration — un vrai
                // cycle de reconnexion forcé, pas une supposition optimiste.
                // ✅ CORRIGÉ (21 août 2026) — android.util.Log va au logcat
                // SEULEMENT, jamais à Support (LogBus) — invisible dans les
                // exports de log_bus_event que Paul m'envoie. logUi() est
                // le bon appel, déjà utilisé partout ailleurs (ex: "TAB
                // registre supprimé" juste au-dessus).
                // ✅ CORRIGÉ (21 août 2026) — trouvé, confirmé par log réel :
                // getController() ne fait que RÉCUPÉRER une session déjà
                // existante — il n'y en a aucune ici, puisque la session
                // du nouveau transport n'a pas encore été créée à ce point
                // précis. getController() retournait null (pas une
                // exception), donc le catch/sleep ne se déclenchait
                // JAMAIS — la boucle tournait à vide, 3 fois, en 38ms
                // total (confirmé par log). getOrCreate() est la bonne
                // méthode — établit vraiment la session si elle n'existe
                // pas, avec le TransportIo déjà ouvert (USB prêt confirmé
                // juste avant, via MediaTransportManager).
                boolean refreshOk = false;
                com.pa.lcr.lcp.transport.TransportIo ioPourRefresh = null;
                try { ioPourRefresh = mediaTransportManager.getByKey(transportKey); } catch (Exception ignored) {}
                for (int tentative = 1; tentative <= 3 && !refreshOk; tentative++) {
                    try {
                        if (ioPourRefresh == null) {
                            logUi(null, "upsertRegisterTabFromScan: refresh reconnexion tentative "
                                    + tentative + "/3 — TransportIo introuvable pour " + transportKey + ", abandon");
                            break;
                        }
                        com.pa.lcr.lcp.DeliveryController dcNouveau =
                                RegisterSessionManager.get(this).getOrCreate(transportKey, node, from, ioPourRefresh);
                        if (dcNouveau != null) {
                            dcNouveau.requestStatus();
                            refreshOk = true;
                            logUi(null, "upsertRegisterTabFromScan: refresh reconnexion OK "
                                    + "sur " + transportKey + " (tentative " + tentative + "/3)");
                        } else {
                            logUi(null, "upsertRegisterTabFromScan: refresh reconnexion tentative "
                                    + tentative + "/3 — getOrCreate a retourné null pour " + transportKey);
                            try { Thread.sleep(600); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                        }
                    } catch (Exception e) {
                        logUi(null, "upsertRegisterTabFromScan: refresh reconnexion tentative "
                                + tentative + "/3 échouée sur " + transportKey + " — " + e.getMessage());
                        try { Thread.sleep(600); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    }
                }
                if (!refreshOk) {
                    logUi(null, "upsertRegisterTabFromScan: refresh reconnexion échoué après 3 "
                            + "tentatives sur " + transportKey + " — migration complétée quand même (best-effort, "
                            + "le backoff normal de GET_DELIVERY_STATUS prendra le relais)");
                }
                // 🔜 AMÉLIORATION FUTURE (14 août 2026, discutée avec Paul —
                // "si on perd la communication... sans oublier la livraison
                // du deeplink") — la migration ci-dessous (suppression de
                // l'ancien tab + création d'un nouveau) fonctionne déjà
                // correctement pour REPEUPLER l'affichage (onTabActivated()
                // relance runInitSequence() sur le nouveau tab — voir
                // RegisterTabFragment). MAIS deux trous restent, pas encore
                // comblés :
                // 1) RIEN ne détecte activement une perte de communication
                //    pour déclencher cette migration — elle dépend d'un
                //    événement passif (USB branché, sonde BT) qui dit "ce
                //    registre est ici maintenant". Sans chien de garde qui
                //    sonde les autres transports connus sur perte de comm
                //    confirmée (handleIoFailure), le tab reste figé, affiché,
                //    avec Live bloqué en attente et aucun ticket_number.
                // 2) Si une livraison deep link est en cours (pollJobUntilDone
                //    tourne sur l'ANCIEN controller/transport), rien ne
                //    garantit aujourd'hui que cette livraison est reprise ou
                //    reconnectée sur le NOUVEAU transport après migration —
                //    le thread de poll pourrait rester accroché à une
                //    instance morte pendant que le nouveau tab repart à zéro,
                //    sans savoir qu'un job était en vol. Il faut transférer
                //    le jobId/l'état actif (ActiveDeliveryStore) vers le
                //    nouveau tab, pas juste recréer l'affichage.
                removeTabAndFragment(oldTabKey, "migrated to " + newTabKey);
            }
        }
        regKeyToTabKey.put(regKey, newTabKey);
          // Pré-populer le serial pour LC3 avant création du fragment
        if (isLc3 && !serial.isEmpty()) {
            try {
                RegisterSessionManager sm = RegisterSessionManager.get(getApplicationContext());
                sm.bindExpectedSerial(node, serial);
            } catch (Exception ignored) {}
        }      

        // 3) upsert tab
        TabSpec existing = tabsByKey.get(newTabKey);
        if (existing == null) {
            TabSpec spec = new TabSpec(newTabKey, mediaShort, transportKey, node, from, serial, isLc3);
            tabsByKey.put(newTabKey, spec);
            addRegisterTabUi(spec);
            logUi(null, "TAB registre ajouté: " + tabLabelOf(mediaShort, node, serial, isLc3));
            // ✅ FIX CRITIQUE (10 août 2026, demande Paul — "pourquoi
            // Reconnexion auto se déclenche alors qu'un tab vient d'être
            // créé") — trouvé : plusieurs flux indépendants (diagnostic,
            // onConfigureMediaActivated, removeTabAndFragment) réagissent
            // chacun séparément au même événement de reconnexion, espacés
            // de plusieurs SECONDES (pas assez rapprochés pour l'anti-rebond
            // de 200ms). Horodatage d'une création de tab réussie, vérifié
            // avant de déclencher "Reconnexion auto" — si un tab vient
            // d'être créé très récemment, ce déclenchement est sauté même
            // si le compte de tabs a transitoirement affiché zéro.
            lastSuccessfulTabCreationMs = System.currentTimeMillis();
        } else {
            TabSpec spec = new TabSpec(newTabKey, mediaShort, transportKey, node, from, serial, isLc3);
            tabsByKey.put(newTabKey, spec);
            updateRegisterTabLabel(newTabKey, tabLabelOf(mediaShort, node, serial, isLc3));
        }

        if (focus) {
            selectRegisterTabByKey(newTabKey);
            showRegisterFragmentByKey(newTabKey);
        } else if (currentTabKey == null) {
            // ✅ CORRIGÉ (24 août 2026, demande Paul — "je ne vois pas le
            // scan de produit... après l'installation et la création du
            // tab") — trouvé, confirmé par log réel (zéro trace d'INIT ou
            // de SCAN-AUTO sur une reconnexion automatique en arrière-plan,
            // focus=false) : sans ce repli, le tab restait visuellement
            // créé mais jamais activé — le Fragment (et donc
            // runInitSequence()/le scan produit) ne se réveille que si
            // l'utilisateur clique manuellement dessus. Même repli déjà
            // présent dans l'AUTRE version de cette méthode (le tab
            // "unknown" placeholder, ligne ~3138) — manquant ici,
            // maintenant cohérent entre les deux chemins.
            android.util.Log.i("MainActivity", "upsertRegisterTabFromScan: aucun tab actif — "
                + "activation automatique de " + newTabKey + " (premier tab, focus=false)");
            selectRegisterTabByKey(newTabKey);
            showRegisterFragmentByKey(newTabKey);
        }
    }

    private void removeAllUnknownSerialTabsBestEffort() {
        try {
            java.util.ArrayList<String> toRemove = new java.util.ArrayList<>();
            // ✅ FIX (6 août 2026, concurrence)
            synchronized (tabsByKey) {
                for (java.util.Map.Entry<String, TabSpec> e : tabsByKey.entrySet()) {
                    if (e == null) continue;
                    TabSpec s = e.getValue();
                    if (s == null) continue;
                    if (s.serialId == null || s.serialId.trim().isEmpty()) {
                        toRemove.add(e.getKey());
                    }
                }
            }
            for (String k : toRemove) {
                removeTabAndFragment(k, "remove legacy unknown tab");
            }
        } catch (Exception ignored) {}
    }

    private void addRegisterTabUi(TabSpec spec) {
        if (tabRegisters == null || spec == null) return;
        TabLayout.Tab t = tabRegisters.newTab();
        t.setTag(spec.tabKey);
        tabRegisters.addTab(t, false);
        // ✅ FIX (7 août 2026, demande Paul — "ajouter une icône à gauche du
        // tab pour faire rafraîchir le tab") — vue personnalisée avec icône
        // cliquable + texte, remplace le setText() simple d'avant.
        View custom = getLayoutInflater().inflate(R.layout.tab_register_custom, null);
        TextView txtLabel = custom.findViewById(R.id.txtTabLabel);
        if (txtLabel != null) txtLabel.setText(tabLabelOf(spec.mediaShort, spec.node, spec.serialId, spec.isLc3));
        ImageView imgRefresh = custom.findViewById(R.id.imgTabRefresh);
        if (imgRefresh != null) {
            imgRefresh.setOnClickListener(v -> onTabRefreshClicked(spec.tabKey));
        }
        t.setCustomView(custom);
    }

    /** ✅ AJOUTÉ (7 août 2026, demande Paul) — clic sur l'icône de
     *  rafraîchissement à gauche d'un tab : relance une vérification de
     *  connexion pour CE tab précis (même chemin que le bouton Status),
     *  sans avoir à ouvrir le tab d'abord. Chaque clic tracé dans Support. */
    private void onTabRefreshClicked(String tabKey) {
        try {
            logUi(null, "[TAB-REFRESH] Clic icône rafraîchir — tabKey=" + tabKey);
            Fragment f = getSupportFragmentManager().findFragmentByTag("regtab_" + tabKey);
            if (f instanceof RegisterTabFragment) {
                ((RegisterTabFragment) f).triggerManualRefreshFromTabIcon();
            } else {
                refreshOneTabMediaStatus(tabKey);
            }
        } catch (Exception ignored) {}
    }

    private void updateRegisterTabLabel(String tabKey, String label) {
        try {
            if (tabRegisters == null) return;
            for (int i = 0; i < tabRegisters.getTabCount(); i++) {
                TabLayout.Tab t = tabRegisters.getTabAt(i);
                if (t == null) continue;
                Object tag = t.getTag();
                if (tag instanceof String && tabKey.equals(tag)) {
                    View custom = t.getCustomView();
                    if (custom != null) {
                        TextView txtLabel = custom.findViewById(R.id.txtTabLabel);
                        if (txtLabel != null) { txtLabel.setText(label); return; }
                    }
                    t.setText(label); // repli si la vue personnalisée n'existe pas encore
                    return;
                }
            }
        } catch (Exception ignored) {}
    }

    private void selectRegisterTabByKey(String tabKey) {
        if (tabRegisters == null || tabKey == null) return;
        for (int i = 0; i < tabRegisters.getTabCount(); i++) {
            TabLayout.Tab t = tabRegisters.getTabAt(i);
            if (t != null && t.getTag() instanceof String && tabKey.equals((String) t.getTag())) {
                t.select();
                return;
            }
        }
    }

    /** ✅ AJOUTÉ (6 nov 2026, demande Paul — écran simplifié) — liste des registres ouverts, pour le
     *  sélecteur de l'écran simplifié (la barre d'onglets est cachée). Chaque entrée :
     *  {tabKey, libellé, "1" si c'est l'onglet actif sinon "0"}. */
    public java.util.List<String[]> registresPourSimplifie() {
        java.util.List<String[]> out = new java.util.ArrayList<>();
        try {
            if (tabRegisters == null) return out;
            int sel = tabRegisters.getSelectedTabPosition();
            for (int i = 0; i < tabRegisters.getTabCount(); i++) {
                TabLayout.Tab t = tabRegisters.getTabAt(i);
                if (t == null || !(t.getTag() instanceof String)) continue;
                String label = "";
                View custom = t.getCustomView();
                if (custom != null) {
                    TextView tv = custom.findViewById(R.id.txtTabLabel);
                    if (tv != null && tv.getText() != null) label = tv.getText().toString();
                }
                if (label.isEmpty() && t.getText() != null) label = t.getText().toString();
                if (label.isEmpty()) label = "Registre " + (i + 1);
                out.add(new String[] { (String) t.getTag(), label, i == sel ? "1" : "0" });
            }
        } catch (Exception e) {
            android.util.Log.w("MainActivity", "registresPourSimplifie ERR: " + e.getMessage());
        }
        return out;
    }

    /** ✅ AJOUTÉ (18 nov 2026) — le chauffeur choisit un autre registre pour le deep link en cours (écran simplifié 2). */
    public boolean relancerDeepLinkSurRegistre(String serial, int node) {
        try { return deepLinkHandler != null && deepLinkHandler.relancerSurAutreRegistre(serial, node); }
        catch (Exception e) { return false; }
    }

    /** Bascule sur un autre registre (même chemin que le toucher d'un onglet). */
    public void choisirRegistrePourSimplifie(String tabKey) {
        selectRegisterTabByKey(tabKey);
    }

    private void showRegisterFragmentByKey(String tabKey) {
        // ✅ AJOUTÉ (26 août 2026, demande Paul — traçage du scan qui ne se
        // déclenche jamais) — trouvé : ce garde était complètement
        // silencieux. Confirmé par log réel : "TAB registre ajouté"
        // apparaît, mais jamais aucune trace INIT/SCAN-AUTO ensuite — très
        // probablement parce que registerContainer n'est pas encore prêt
        // à ce moment précis (syncTabsFromActiveSessions tourne ~400ms
        // après onStart, peut arriver avant que la vue soit complètement
        // liée sur certains appareils/démarrages à froid).
        if (registerContainer == null) {
            android.util.Log.w("MainActivity", "showRegisterFragmentByKey: ABANDON — registerContainer "
                + "encore null pour tabKey=" + tabKey + " — le Fragment ne sera jamais activé, INIT/SCAN ne tourneront jamais");
            try { com.pa.lcr.lcp.log.LogBus.err(0, "MainActivity.showRegisterFragmentByKey",
                new Exception("registerContainer null — tab " + tabKey + " jamais activé")); } catch (Exception ignored) {}
            return;
        }
        if (tabKey == null) return;
        TabSpec spec = tabsByKey.get(tabKey);
        if (spec == null) {
            android.util.Log.w("MainActivity", "showRegisterFragmentByKey: ABANDON — aucun spec trouvé pour tabKey=" + tabKey);
            return;
        }

        // ✅ B1 FSM: activer le transport du tab (évite boutons morts après switch)
        ensureActiveTransport(spec.transportKey, "TAB_SWITCH");

        currentTabKey = tabKey;
        currentRegNode = spec.node;
        sNodeActif = spec.node;

        if (txtActiveNode != null) {
            txtActiveNode.setText("Node actif : " + tabLabelOf(spec.mediaShort, spec.node, spec.serialId, spec.isLc3));
        }

        FragmentManager fm = getSupportFragmentManager();
        String tag = "regtab_" + tabKey;
        Fragment existing = fm.findFragmentByTag(tag);
        // Recréer si serial manquant dans le fragment existant

        boolean needsRebuild = false;
            if (existing instanceof RegisterTabFragment) {
                String existingSerial = ((RegisterTabFragment) existing).getSerialFromArgs();
                int existingNode = ((RegisterTabFragment) existing).getNodeFromArgs(); // ← ajouter
                needsRebuild = (spec.serialId != null && !spec.serialId.trim().isEmpty()
                        && !spec.serialId.trim().equals(existingSerial != null ? existingSerial.trim() : ""))
                    || (spec.node != existingNode); // ← ajouter
            }

        Fragment f = (existing != null && !needsRebuild) ? existing
                : RegisterTabFragment.newInstance(spec.node, spec.from, spec.serialId, spec.transportKey);
        FragmentTransaction tx = fm.beginTransaction();
        tx.replace(R.id.registerContainer, f, tag);
        tx.setReorderingAllowed(true);
        tx.commitAllowingStateLoss();
        ui.postDelayed(() -> refreshOneTabMediaStatus(tabKey), 50);
        ui.postDelayed(() -> {
            try {
             Fragment ff = getSupportFragmentManager().findFragmentByTag("regtab_" + tabKey);
             if (ff instanceof RegisterTabFragment) {
                // ✅ CORRIGÉ (14 sept 2026, demande Paul — "je me fais
                // basculer sur fieldservice... je veux voir les fichiers
                // json") — trouvé, confirmé par nouveau_7.txt AVEC pile
                // d'appel complète cette fois : deux tentatives de
                // debounce précédentes échouaient parce qu'elles étaient
                // posées dans upsertRegisterTabFromScan(), avant ce
                // point — mais CE point-ci (onTabActivated(), appelé ici
                // et seulement ici) est le vrai et unique endroit où
                // runInitSequence() finit par se redéclencher, peu
                // importe laquelle des multiples branches de
                // upsertRegisterTabFromScan() ou des multiples appelants
                // (handleDeepLink()/resolveIfActiveMatches,
                // lancerLivraison() ligne ~706,
                // onConfigureMediaActivated() ligne ~7557 — les trois
                // confirmés dans la vraie pile d'appel) a mené jusqu'ici.
                // Un seul anti-rebond, au seul endroit qui compte
                // vraiment, couvre maintenant tous les appelants
                // présents et futurs sans avoir à les traquer un par un.
                boolean reactivationRecenteOnTabActivated =
                    tabKey.equals(lastTabActivatedKey)
                    && (System.currentTimeMillis() - lastTabActivatedAtMs) < 1500;
                lastTabActivatedKey = tabKey;
                lastTabActivatedAtMs = System.currentTimeMillis();
                if (reactivationRecenteOnTabActivated) {
                    android.util.Log.i("MainActivity", "showRegisterFragmentByKey: onTabActivated() sauté — "
                        + tabKey + " déjà activé il y a moins de 1500ms (même événement rejoué par un autre appelant)");
                } else {
                    ((RegisterTabFragment) ff).onTabActivated();
                }
             }
            } catch (Exception ignored) {}
        }, 100);        
    }

    /**
     * ✅ Clear ciblé A1: retire TAB + Fragment explicitement.
     */
    private void attachTabLongPressListeners() {
        if (tabRegisters == null) return;
        android.view.ViewGroup strip = (android.view.ViewGroup) tabRegisters.getChildAt(0);
        if (strip == null) return;
        for (int i = 0; i < strip.getChildCount(); i++) {
            android.view.View tabView = strip.getChildAt(i);
            final int idx = i;
            tabView.setOnLongClickListener(v -> {
                TabLayout.Tab tab = tabRegisters.getTabAt(idx);
                if (tab == null) return true;
                Object tag = tab.getTag();
                if (!(tag instanceof String)) return true;
                showTabContextDialog((String) tag, tab.getText() != null ? tab.getText().toString() : "");
                return true;
            });
        }
    }

    private void showTabContextDialog(String tabKey, String tabLabel) {
        new androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(tabLabel)
            .setItems(new String[]{"Reconnect", "Supprimer"}, (dialog, which) -> {
                if (which == 0) {
                    // Reconnect
                    FragmentManager fm = getSupportFragmentManager();
                    Fragment f = fm.findFragmentByTag("regtab_" + tabKey);
                    if (f instanceof RegisterTabFragment) {
                        selectRegisterTabByKey(tabKey);
                        showRegisterFragmentByKey(tabKey);
                        ((RegisterTabFragment) f).reconnectFromDialog();
                    }
                } else {
                    // Supprimer
                    new androidx.appcompat.app.AlertDialog.Builder(this)
                        .setTitle("Supprimer le tab ?")
                        .setMessage("Supprimer " + tabLabel + " ?")
                        .setPositiveButton("Supprimer", (d, w) -> {
                            removeTabAndFragment(tabKey, "user deleted");
                            // Si plus aucun tab registre → afficher tab par défaut
                            if (tabRegisters != null && tabRegisters.getTabCount() == 0) {
                                showPage(0); // retour à MAIN
                                logUi(null, "Tous les tabs supprimés — retour MAIN");
                            }
                        })
                        .setNegativeButton("Annuler", null)
                        .show();
                }
            })
            .show();
    }

    // ✅ ÉLARGI (25 août 2026, demande Paul — "si la déconnexion est
    // persistante il faut prendre le même principe que si je viens juste
    // de supprimer le tab") — visibilité élargie (package-private au lieu
    // de private) pour que RegisterConnectionHelper puisse réutiliser
    // EXACTEMENT le même mécanisme de suppression que le bouton manuel,
    // au lieu de maintenir un chemin de reconnexion séparé et inférieur
    // (le dialogue diagnostic, dont on vient de confirmer par log réel
    // qu'il abandonne bien avant qu'une vraie reconnexion BT ait le temps
    // de se terminer).
    void removeTabAndFragment(String tabKey, String reason) {
        if (tabKey == null) return;

        tabsByKey.remove(tabKey);

        // remove regKey mapping entries pointing to this tabKey
        // ✅ FIX (6 août 2026, concurrence)
        try {
            java.util.ArrayList<String> toRemove = new java.util.ArrayList<>();
            synchronized (regKeyToTabKey) {
                for (java.util.Map.Entry<String, String> e : regKeyToTabKey.entrySet()) {
                    if (e == null) continue;
                    if (tabKey.equals(e.getValue())) toRemove.add(e.getKey());
                }
            }
            for (String k : toRemove) regKeyToTabKey.remove(k);
        } catch (Exception ignored) {}

        // remove tab UI
        try {
            if (tabRegisters != null) {
                for (int i = 0; i < tabRegisters.getTabCount(); i++) {
                    TabLayout.Tab t = tabRegisters.getTabAt(i);
                    if (t == null) continue;
                    Object tag = t.getTag();
                    if (tag instanceof String && tabKey.equals(tag)) {
                        tabRegisters.removeTabAt(i);
                        break;
                    }
                }
            }
        } catch (Exception ignored) {}

        // remove fragment explicitly
        try {
            FragmentManager fm = getSupportFragmentManager();
            String ftag = "regtab_" + tabKey;
            Fragment f = fm.findFragmentByTag(ftag);
            if (f != null) {
                FragmentTransaction tx = fm.beginTransaction();
                tx.remove(f);
                tx.commitAllowingStateLoss();
        ui.postDelayed(() -> refreshOneTabMediaStatus(tabKey), 50);
            }
        } catch (Exception ignored) {}

        if (tabKey.equals(currentTabKey)) {
            currentTabKey = null;
            currentRegNode = -1;
            sNodeActif = -1;
            try {
                if (tabRegisters != null && tabRegisters.getTabCount() > 0) {
                    TabLayout.Tab t0 = tabRegisters.getTabAt(0);
                    if (t0 != null) t0.select();
                    Object tag = (t0 != null) ? t0.getTag() : null;
                    if (tag instanceof String) showRegisterFragmentByKey((String) tag);
                }
            } catch (Exception ignored) {}
        }

        logUi(null, "TAB registre supprimé: " + tabKey + (reason != null ? (" (" + reason + ")") : ""));

        // ✅ FIX (5 août 2026, demande Paul — "en toute circonstance il faut
        // remettre un tab vide ou un bouton reconnect s'il n'y a plus de
        // tab, on peut pas faire reconnect ou supprimer dans le tab car il
        // n'y en a plus") — quand le DERNIER tab disparaît, il n'y a plus
        // aucun moyen dans l'UI de déclencher une reconnexion (pas de tab,
        // donc pas de bouton Status/Reconnect à cliquer). Plutôt que
        // d'ajouter un nouvel élément UI (risqué à modifier en aveugle dans
        // le layout XML), on déclenche automatiquement une tentative de
        // reconnexion via le même point d'entrée unifié que Diagnostic
        // utilise — le résultat est le même que si l'utilisateur avait pu
        // cliquer "Reconnecter", sans dépendre d'un bouton qui n'existe pas
        // dans cet état.
        // ✅ FIX CRITIQUE (12 août 2026, demande Paul — retracé un vrai
        // délai de 19s dans le démarrage d'une livraison) — trouvé : cette
        // vérification se déclenchait IMMÉDIATEMENT, sans aucun délai de
        // grâce. Pendant une migration légitime (removeTabAndFragment
        // appelée avec "migrated to..." — l'ancien tab est retiré, un
        // nouveau est sur le point d'apparaître juste après), cette
        // vérification tombait sur la fenêtre transitoire à zéro tab et
        // déclenchait TOUTE la cascade de reconnexion automatique
        // (martèlement getOrCreate, re-scan, etc.) même si un nouveau tab
        // allait apparaître dans les millisecondes suivantes — retardant
        // directement le démarrage réel de la livraison. Corrigé : un
        // court délai de grâce avant de conclure "vraiment plus rien" —
        // si un nouveau tab est apparu entre-temps (migration normale),
        // rien ne se déclenche.
        ui.postDelayed(() -> {
            try {
            if (tabRegisters == null || tabRegisters.getTabCount() == 0) {
                // ✅ AJOUTÉ (20 août 2026, demande Paul — "je supprime le
                // tab, je fais la validation, je reviens dans main le tab
                // est de nouveau présent") — trouvé : ce mécanisme
                // (séparé du chien de garde probeKnownTransportsForLostRegister,
                // déjà protégé) recréait le tab automatiquement PENDANT
                // qu'une validation manuelle tournait, causant exactement
                // le conflit (deux connexions simultanées au même
                // appareil → IOException). Suspendu ici aussi.
                if (isValidationEnCours()) {
                    logUi(null, "Plus aucun tab — reconnexion auto suspendue (validation manuelle en cours)");
                    return;
                }
                // ✅ FIX (7 août 2026, demande Paul — coupe-circuit) — vérifié
                // AVANT le refroidissement simple : si le circuit est déjà
                // ouvert (boucle détectée précédemment), on n'essaie même
                // plus, peu importe le temps écoulé, tant que l'utilisateur
                // n'a pas agi manuellement depuis Configure.
                if (autoReconnectCircuitBroken) {
                    logUi(null, "Reconnexion auto désactivée (boucle détectée précédemment) — "
                        + "passe par Configure pour reconnecter manuellement");
                    return;
                }
                long nowCooldown = System.currentTimeMillis();

                // Détection du patron de boucle : compte les tentatives dans une
                // fenêtre glissante de 30s, peu importe le refroidissement de 3s.
                if (nowCooldown - autoReconnectStreakWindowStartMs > AUTO_RECONNECT_STREAK_WINDOW_MS) {
                    autoReconnectStreakWindowStartMs = nowCooldown;
                    autoReconnectStreakCount = 0;
                }
                autoReconnectStreakCount++;
                if (autoReconnectStreakCount > AUTO_RECONNECT_STREAK_LIMIT) {
                    autoReconnectCircuitBroken = true;
                    logUi(null, "⚠ Boucle de reconnexion détectée (" + autoReconnectStreakCount
                        + " tentatives en moins de 30s) — automatique COUPÉ, passage forcé à Configure");
                    runOnUiThread(() -> {
                        try {
                            showPage(2);
                            Toast.makeText(this, "⚠ Reconnexion automatique arrêtée (boucle détectée) — "
                                + "vérifie la connexion depuis Configure", Toast.LENGTH_LONG).show();
                        } catch (Exception ignored) {}
                    });
                    return;
                }

                if (nowCooldown - lastAutoReconnectAttemptMs < AUTO_RECONNECT_COOLDOWN_MS) {
                    logUi(null, "Plus aucun tab (transitoire, probablement pendant une migration) — "
                        + "reconnexion auto sautée, une tentative vient déjà de se produire");
                    return;
                }
                // ✅ FIX CRITIQUE (10 août 2026, demande Paul — "pourquoi
                // Reconnexion auto se déclenche alors qu'un tab vient d'être
                // créé") — un tab créé avec succès très récemment (moins de
                // 3s) signifie presque certainement que le compte de tabs à
                // zéro observé ici est transitoire (un AUTRE tab est en train
                // d'être créé par un flux séparé au même moment), pas une
                // vraie perte de connexion — sauter cette tentative plutôt
                // que de lancer une reconnexion redondante qui vient ajouter
                // du trafic LCP sur un registre déjà en train de se
                // reconnecter ailleurs.
                if (nowCooldown - lastSuccessfulTabCreationMs < AUTO_RECONNECT_COOLDOWN_MS) {
                    logUi(null, "Plus aucun tab (mais un tab vient d'être créé avec succès il y a "
                        + (nowCooldown - lastSuccessfulTabCreationMs) + "ms) — reconnexion auto sautée, "
                        + "probablement un flux séparé déjà en train de gérer la reconnexion");
                    return;
                }
                lastAutoReconnectAttemptMs = nowCooldown;
                logUi(null, "Plus aucun tab — tentative de reconnexion automatique déclenchée");
                // ✅ FIX (6 août 2026, demande Paul — "on devrait toujours
                // avoir un tab si pas de registre, sinon un par défaut") —
                // déterminer un node de repli AVANT le thread d'arrière-plan
                // (tabKey du tab qu'on vient de retirer est le meilleur indice
                // disponible ici).
                int fallbackNode = -1;
                try {
                    String[] parts = tabKey.split(":");
                    if (parts.length >= 2) fallbackNode = Integer.parseInt(parts[1].trim());
                } catch (Exception ignored) {}
                final int fFallbackNode = fallbackNode;
                new Thread(() -> {
                    try {
                        com.pa.lcr.lcp.MultiRegisterApiFacadeImpl facadeAuto =
                            new com.pa.lcr.lcp.MultiRegisterApiFacadeImpl(this);
                        com.pa.lcr.lcp.ApiResult r = facadeAuto.api_registerConnectAuto(null, null);
                        android.util.Log.i("MainActivity", "Reconnexion auto (plus de tab) — code="
                            + (r != null ? r.code : "null") + " msg=" + (r != null ? r.msg : "null"));
                        // ✅ Repli : si la reconnexion auto n'a rien trouvé, afficher quand
                        // même un tab "inconnu" (mécanisme déjà existant, voir
                        // ensureRegisterTab()) — jamais laisser l'écran complètement vide,
                        // sans aucun moyen d'interagir (Status/Reconnecter/Supprimer).
                        if (r == null || r.code != 1) {
                            int nodeToUse = fFallbackNode;
                            if (nodeToUse <= 0) {
                                try {
                                    java.util.List<String[]> known = com.pa.lcr.lcp.RegisterSessionManager
                                        .get(this).listKnownRegisters();
                                    if (known != null && !known.isEmpty()) {
                                        nodeToUse = Integer.parseInt(known.get(0)[0]);
                                    }
                                } catch (Exception ignored2) {}
                            }
                            if (nodeToUse <= 0) nodeToUse = 250; // dernier repli — node par défaut du camion
                            final int fNodeToUse = nodeToUse;
                            runOnUiThread(() -> {
                                if (tabRegisters == null || tabRegisters.getTabCount() == 0) {
                                    ensureRegisterTab(fNodeToUse, 255, true);
                                    logUi(null, "Reconnexion auto sans résultat — tab par défaut affiché (node="
                                        + fNodeToUse + ") pour permettre une action manuelle");
                                }
                            });
                        }
                    } catch (Exception ignored) {}
                }).start();
            }
            } catch (Exception ignored) {}
        }, 800);
    }

    // ✅ AJOUTÉ (25 août 2026, demande Paul — "on corrige l'écran
    // diagnostique... réessayer fait le même principe qu'après la
    // suppression du tab") — méthode SÉPARÉE, ne touche PAS à
    // removeTabAndFragment() ci-dessus (laissée intacte, comme demandé).
    // Trouve le tabKey réel associé à un #série+node, puis délègue à
    // removeTabAndFragment() telle quelle — pour que le bouton
    // "Réessayer" du dialogue diagnostic puisse déclencher exactement le
    // même comportement qu'une suppression manuelle de tab.
    void removeTabBySerial(String serialId, int node, String reason) {
        if (serialId == null || serialId.trim().isEmpty()) return;
        String tabKeyTrouve = null;
        synchronized (tabsByKey) {
            for (java.util.Map.Entry<String, TabSpec> e : tabsByKey.entrySet()) {
                TabSpec s = e.getValue();
                if (s != null && serialId.trim().equalsIgnoreCase(s.serialId)
                        && (node <= 0 || s.node == node)) {
                    tabKeyTrouve = e.getKey();
                    break;
                }
            }
        }
        if (tabKeyTrouve != null) {
            removeTabAndFragment(tabKeyTrouve, reason);
        } else {
            android.util.Log.i("MainActivity", "removeTabBySerial: aucun tab trouvé pour serial="
                    + serialId + " node=" + node);
        }
    }

    // =========================
    // ✅ Serial plausibility (évite les serial garbage: "��")
    // =========================
    private static boolean isPlausibleSerial(String serial) {
        if (serial == null) return false;
        String s = serial.trim();
        if (s.isEmpty()) return false;
        if (s.indexOf('�') >= 0) return false; // unicode replacement char
        if (s.length() < 4 || s.length() > 32) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7F) return false; // control
            boolean ok = (c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || c == '-' || c == '_' || c == '.';
            if (!ok) return false;
        }
        return true;
    }

    private static final class ProbeResult {
        final boolean ok;
        final String serial;
        final String reason;
        ProbeResult(boolean ok, String serial, String reason) {
            this.ok = ok;
            this.serial = serial;
            this.reason = reason;
        }
        static ProbeResult ok(String serial) { return new ProbeResult(true, serial, null); }
        static ProbeResult fail(String reason) { return new ProbeResult(false, null, reason); }
    }

    /**
     * Probe best-effort équivalent à un Status(B) minimal:
     * - MachineStatus (best-effort)
     * - 0x28 delivery status (timeout court)
     * - #80 serial (timeout court)
     */
    private ProbeResult probeRegisterReadable(TransportIo io, int node, int from, String expectedSerial) {
        if (io == null || !io.isOpen()) return ProbeResult.fail("transport_not_ready");
        if (node < 1 || node > 250) return ProbeResult.fail("node_invalid");
        if (from < 0 || from > 255) from = 255;
        // ✅ FIX CRITIQUE (12 août 2026, demande Paul — "bon tu fais quoi
        // avec ça" — après avoir confirmé avec lcr_resolve_diagnostic.py
        // que le registre reste propre même à un rythme soutenu, la vraie
        // cause des tempêtes rc=0x26 dans l'app se trouvait ici : cette
        // fonction créait un LcpLink NEUF, non protégé par le verrou
        // partagé, à CHAQUE appel — même si une vraie session vivante
        // existait déjà pour ce transport+node. Plus tôt aujourd'hui,
        // j'avais ajouté une garde chez UN SEUL appelant
        // (onConfigureMediaActivated) — mais cette fonction a plusieurs
        // autres appelants (finalizeTcpRegisterTab, boucles de scan
        // node 1-250, etc.) qui restaient tous exposés au même risque.
        // Corrigé ICI, à la source — protège maintenant TOUS les
        // appelants d'un coup, peu importe lesquels.
        try {
            String tk = io.getKey();
            if (tk != null && !tk.trim().isEmpty()) {
                DeliveryController dcExistant =
                    com.pa.lcr.lcp.RegisterSessionManager.get(this).getController(tk, node);
                if (dcExistant != null && !dcExistant.isStopped()) {
                    // Session vivante déjà confirmée pour ce transport+node —
                    // réutilise le #série déjà connu plutôt que de créer un
                    // deuxième LcpLink concurrent sur le même transport.
                    for (String[] known : com.pa.lcr.lcp.RegisterSessionManager.get(this).listKnownRegisters()) {
                        if (known == null || known.length < 3) continue;
                        if (!String.valueOf(node).equals(known[0])) continue;
                        if (tk.equals(known[2])) {
                            String serialConnu = known[1];
                            if (expectedSerial != null && !expectedSerial.trim().isEmpty()
                                    && !expectedSerial.trim().equalsIgnoreCase(serialConnu)) {
                                return ProbeResult.fail("serial_mismatch(" + expectedSerial + " != " + serialConnu + ")");
                            }
                            android.util.Log.i("MainActivity", "probeRegisterReadable: session déjà active pour " + tk
                                + " node=" + node + " — sonde brute évitée, #série réutilisé=" + serialConnu);
                            return ProbeResult.ok(serialConnu);
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        try {
            LcpLink tmp = new LcpLink(io, node, from, true);
            try { tmp.opGetMachineStatus(); } catch (Exception ignored) {}
            try { tmp.opDeliveryStatus(450); } catch (Exception ignored) {}
            String serial = decodeAz(tmp.opGetField(80, 750));
            if (!isPlausibleSerial(serial)) return ProbeResult.fail("serial_invalid");
            if (expectedSerial != null && !expectedSerial.trim().isEmpty()) {
                String exp = expectedSerial.trim();
                if (!serial.equalsIgnoreCase(exp)) {
                    return ProbeResult.fail("serial_mismatch(" + exp + " != " + serial + ")");
                }
            }
            return ProbeResult.ok(serial);
        } catch (Exception e) {
            return ProbeResult.fail("probe_err:" + safeMsg(e));
        }
    }

// =========================
    // Scan registres Option B (0x28 + #80 + #23) - AUTORITAIRE
    // =========================
// =========================
// Scan registres Option B (0x28 + #80 + #23) - AUTORITAIRE
// ✅ Option B strict: tout passe par TransportIo (USB/BT)
// =========================

    // =========================
    // CONFIGURE: Scan registres par média (USB / BT / Wi‑Fi)
    // - Un scan = un seul média.
    // - Résultats affichés sous la section correspondante (serial complet + node + TO/FROM).
    // - Tabs MAIN: libellé abrégé (6 derniers) : MEDIA - <last6> - <node>.
    // =========================

    private void scanRegistersUsbOnly() {
        TransportIo io = null;
        try {
            if (mediaTransportManager != null) {
                io = mediaTransportManager.getByKey(MediaTransportManager.KEY_USB);
            }
        } catch (Exception ignored) {}
        if (io == null || !io.isOpen()) {
            logUi(null, "Scan USB registres: USB non prêt. Faire Scan USB (devices) + Ouvrir/Ping.");
            toast("Scan USB registres: USB non prêt");
            return;
        }
        ensureActiveTransport(io.getKey(), "SCAN_USB");
 scanRegistersWithIo(io, io.getKey(), txtUsbRegsFound);
    }

    private void scanRegistersBtOnly() {
        if (mediaTransportManager == null) return;
        // Scanner tous les transports BT connectés
        try {
            for (TransportSnapshot s : mediaTransportManager.listSnapshots()) {
                if (s == null || s.key == null) continue;
                if (!s.key.toUpperCase().startsWith("BT:")) continue;
                if (s.status == TransportStatus.DISCONNECTED || s.status == TransportStatus.ERROR) continue;
                TransportIo io = mediaTransportManager.getByKey(s.key);
                if (io == null || !io.isOpen()) continue;
                final TransportIo ioFinal = io;
                final String keyFinal = s.key;
                scanExec.execute(() -> scanRegistersWithIo(ioFinal, keyFinal, txtBtRegsFound));
            }
        } catch (Exception e) {
            logUi(null, "Scan BT registres: erreur: " + e.getMessage());
        }
    }

    // ✅ TCP (N-Port raw passthrough) — connexion manuelle via 4 cases d'octets
    // IP (xxx.xxx.xxx.xxx), même style visuel vert que BT/USB. Node optionnel :
    // si rempli, connexion directe à ce node (comme BT), sinon détection auto.
    private void connectTcpManual() {
        String o1 = readOctet(edtTcpOctet1);
        String o2 = readOctet(edtTcpOctet2);
        String o3 = readOctet(edtTcpOctet3);
        String o4 = readOctet(edtTcpOctet4);
        if (o1 == null || o2 == null || o3 == null || o4 == null) {
            toast("TCP: adresse IP incomplète (4 cases requises)");
            return;
        }
        String ip = o1 + "." + o2 + "." + o3 + "." + o4;

        String portStr = (edtTcpPort != null && edtTcpPort.getText() != null)
                ? edtTcpPort.getText().toString().trim() : "";
        int port;
        try {
            port = portStr.isEmpty()
                    ? com.pa.lcr.lcp.api.WifiRegisterScanController.DEFAULT_RAW_PORT
                    : Integer.parseInt(portStr);
        } catch (NumberFormatException e) {
            toast("TCP: port invalide");
            return;
        }

        int expectedNode = -1;
        String nodeStr = (edtTcpNode != null && edtTcpNode.getText() != null)
                ? edtTcpNode.getText().toString().trim() : "";
        if (!nodeStr.isEmpty()) {
            try {
                int n = Integer.parseInt(nodeStr);
                if (n < 1 || n > 250) { toast("TCP: node invalide (1..250)"); return; }
                expectedNode = n;
            } catch (NumberFormatException e) {
                toast("TCP: node invalide (1..250)");
                return;
            }
        }
        connectTcpTo(ip, port, expectedNode);
    }

    // ✅ Lit un octet IP (0-255) depuis une case, ou null si vide/invalide.
    private String readOctet(android.widget.EditText edt) {
        if (edt == null || edt.getText() == null) return null;
        String s = edt.getText().toString().trim();
        if (s.isEmpty()) return null;
        try {
            int v = Integer.parseInt(s);
            if (v < 0 || v > 255) return null;
            return String.valueOf(v);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ✅ Connexion TCP réutilisable — appelée par la saisie manuelle ET par
    // le bouton Connect de chaque ligne de la liste des N-Port connus.
    // expectedNode : -1 = détection auto (LC3 puis boucle LCR-II), sinon
    // connexion directe à ce node précis (comme connectManualWithIo pour BT).
    private void connectTcpTo(final String ip, final int port) {
        connectTcpTo(ip, port, -1);
    }

    // ✅ AJOUTÉ (14 août 2026, demande Paul — "valider les connexions au
    // média... on doit sonder les autres transports disponibles") — chien de
    // garde sur perte de communication confirmée. Volet TCP construit,
    // réutilise connectTcpTo() déjà existante et testée (pas de nouvelle
    // logique de socket). Volet BT/USB PAS construit ici — nécessite
    // l'énumération des appareils appairés (BluetoothAdapter) et des
    // périphériques USB attachés, une surface différente que je n'ai pas
    // explorée aujourd'hui — à faire en prochaine incrémentation plutôt que
    // deviner à l'aveugle en fin de session.
    private volatile long lastWatchdogProbeMs = 0L;
    // ✅ AJOUTÉ (14 août 2026) — dernier #série/node connu sur USB, capturé
    // au moment du détachement, pour permettre au Snackbar "Connecter" de
    // chercher CE registre précis à travers tous les médias candidats.
    private volatile String lastKnownSerialUsb = null;
    private volatile int lastKnownNodeUsb = 250;
    private static final long WATCHDOG_PROBE_COOLDOWN_MS = 15_000;

    /** Appelée quand un DeliveryController signale une vraie déconnexion
     *  (shutdown réel, pas juste un changement d'état normal). Sonde les
     *  transports disponibles pour retrouver le même registre (#série)
     *  ailleurs, et déclenche la migration existante (upsertRegisterTabFromScan)
     *  si trouvé. */
    // ✅ RÉÉCRIT (14 août 2026, demande Paul — "elle s'appelle démarrer la
    // validation") — la première version ne couvrait que TCP. Trouvé la
    // vraie fonction déjà existante dans Configure ("Démarrer la
    // validation" / validerCandidats() + validerUnCandidatLectureSeule()) —
    // elle énumère DÉJÀ USB + tous les BT appairés + tous les TCP connus,
    // et fait une VRAIE sonde (connexion réelle, lecture du #série),
    // lecture seule et sécuritaire. Réutilisée ici telle quelle plutôt que
    // de réinventer une deuxième énumération partielle.
    public void probeKnownTransportsForLostRegister(String serial, int node, String deadTransportKey) {
        if (serial == null || serial.trim().isEmpty()) return;
        // ✅ AJOUTÉ (20 août 2026) — suspend le chien de garde pendant
        // qu'une validation manuelle est en cours (voir déclaration de
        // validationEnCours) — évite deux connexions simultanées au même
        // appareil BT.
        if (isValidationEnCours()) {
            android.util.Log.i("MainActivity", "probeKnownTransportsForLostRegister: validation manuelle en cours, suspendu");
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastWatchdogProbeMs < WATCHDOG_PROBE_COOLDOWN_MS) {
            android.util.Log.i("MainActivity", "probeKnownTransportsForLostRegister: cooldown actif, ignoré");
            return;
        }
        lastWatchdogProbeMs = now;
        android.util.Log.i("MainActivity", "probeKnownTransportsForLostRegister: recherche de #série=" + serial
                + " node=" + node + " ailleurs que " + deadTransportKey);
        try { com.pa.lcr.lcp.log.LogBus.ui(0, "[MEDIA][TENTATIVE] Recherche #série=" + serial
                + " sur un autre transport que " + deadTransportKey); } catch (Exception ignored) {}
        scanExec.execute(() -> {
            java.util.List<String> candidats = new java.util.ArrayList<>();
            candidats.add("USB");
            try {
                for (BluetoothDevice d : btBonded) {
                    if (d == null) continue;
                    if (estImprimanteBt(d)) continue; // jamais sonder une imprimante (30 oct 2026)
                    candidats.add("BT:" + d.getAddress());
                }
            } catch (Exception ignored) {}
            try {
                com.pa.lcr.lcp.storage.KnownTcpDeviceStore store =
                        new com.pa.lcr.lcp.storage.KnownTcpDeviceStore(this);
                org.json.JSONArray known = store.listKnown();
                for (int i = 0; i < known.length(); i++) {
                    org.json.JSONObject o = known.optJSONObject(i);
                    if (o == null) continue;
                    String ip = o.optString("ip", "");
                    int port = o.optInt("port", 0);
                    if (!ip.isEmpty()) candidats.add("TCP:" + ip + ":" + port);
                }
            } catch (Exception ignored) {}

            for (String candidatKey : candidats) {
                if (candidatKey.equals(deadTransportKey)) continue; // même transport mort, pas la peine
                String resultat;
                try {
                    resultat = validerUnCandidatLectureSeule(candidatKey);
                } catch (Exception e) {
                    try { com.pa.lcr.lcp.log.LogBus.err(0, "MainActivity.probeKnownTransportsForLostRegister",
                            new Exception(candidatKey + " — " + e.getMessage())); } catch (Exception ignored) {}
                    continue;
                }
                try { com.pa.lcr.lcp.log.LogBus.ui(0, "[MEDIA][TENTATIVE] " + candidatKey + " — "
                        + (resultat != null ? resultat.replace("\n", " ") : "aucun résultat")); } catch (Exception ignored) {}
                if (resultat == null || !resultat.startsWith("✅")) continue;
                int idx = resultat.indexOf("#série=");
                if (idx < 0) continue;
                String foundSerial = resultat.substring(idx + 7).split("[ (]")[0].trim();
                if (!serial.trim().equalsIgnoreCase(foundSerial)) continue;

                android.util.Log.i("MainActivity", "probeKnownTransportsForLostRegister: trouvé #série=" + serial
                        + " sur " + candidatKey + " — déclenchement de la migration");
                try { com.pa.lcr.lcp.log.LogBus.ui(0, "[MEDIA][CONNEXION] #série=" + serial
                        + " retrouvé sur " + candidatKey + " — migration en cours"); } catch (Exception ignored) {}

                // ✅ AJOUTÉ (14 août 2026, demande Paul — "garder en mémoire
                // la livraison à faire qui arrive du deeplink") — le #mac
                // (transport) déjà persisté dans ActiveDeliveryStore (dès la
                // réception du deep link, PENDING puis STARTED) devient
                // périmé si le média change en cours de route — rien ne le
                // mettait à jour jusqu'ici. Corrigé ici, au moment précis où
                // le registre est retrouvé sur un autre transport : on
                // réécrit l'entrée avec le NOUVEAU transport, en conservant
                // tout le reste (WO, jobId, produit, preset, statut) tel
                // quel — pour que le nouveau tab, une fois créé, retrouve la
                // bonne livraison en vol au lieu d'un transport mort.
                try {
                    com.pa.lcr.lcp.storage.ActiveDeliveryStore ads =
                            new com.pa.lcr.lcp.storage.ActiveDeliveryStore(this);
                    com.pa.lcr.lcp.storage.ActiveDeliveryStore.ActiveDelivery existing = ads.load();
                    if (existing != null && serial.trim().equalsIgnoreCase(existing.serialId)) {
                        String newMac = candidatKey.startsWith("BT:") ? candidatKey.substring(3)
                                : candidatKey.equals("USB") ? "USB" : candidatKey;
                        ads.save(existing.woNum, existing.woIdGuid, existing.jobId,
                                newMac, node, existing.serialId,
                                existing.produit, existing.preset, existing.status);
                        android.util.Log.i("MainActivity", "probeKnownTransportsForLostRegister: "
                                + "ActiveDeliveryStore mis à jour — transport " + existing.mac + " → " + newMac
                                + " (jobId=" + existing.jobId + ", status=" + existing.status + ")");
                        try { com.pa.lcr.lcp.log.LogBus.ui(0, "[MEDIA][CONTINUITÉ] Livraison en vol "
                                + "(WO=" + existing.woNum + ", jobId=" + existing.jobId
                                + ") transférée vers " + candidatKey); } catch (Exception ignored) {}
                    }
                } catch (Exception e) {
                    android.util.Log.w("MainActivity", "probeKnownTransportsForLostRegister: "
                            + "échec mise à jour ActiveDeliveryStore — " + e.getMessage());
                }

                runOnUiThread(() -> {
                    if (candidatKey.startsWith("TCP:")) {
                        String[] parts = candidatKey.substring(4).split(":");
                        if (parts.length == 2) connectTcpTo(parts[0], Integer.parseInt(parts[1]), node);
                    } else if (candidatKey.startsWith("BT:")) {
                        String mac = candidatKey.substring(3);
                        try { onConfigureMediaActivated(MediaTransportManager.btKey(mac), "WATCHDOG_FOUND_ELSEWHERE"); }
                        catch (Exception ignored) {}
                    } else if (candidatKey.equals("USB")) {
                        try { onConfigureMediaActivated(MediaTransportManager.KEY_USB, "WATCHDOG_FOUND_ELSEWHERE"); }
                        catch (Exception ignored) {}
                    }
                });
                return; // un seul candidat à la fois
            }
            android.util.Log.i("MainActivity", "probeKnownTransportsForLostRegister: aucun candidat trouvé pour #série=" + serial);
            try { com.pa.lcr.lcp.log.LogBus.ui(0, "[MEDIA][ÉCHEC] #série=" + serial
                    + " introuvable sur les transports disponibles"); } catch (Exception ignored) {}
        });
    }

    private void connectTcpTo(final String ip, final int port, final int expectedNode) {
        if (txtTcpStatus != null) txtTcpStatus.setText("Statut : connexion en cours vers " + ip + ":" + port + "...");

        scanExec.execute(() -> {
            com.pa.lcr.lcp.api.WifiRegisterScanController ctl =
                    new com.pa.lcr.lcp.api.WifiRegisterScanController(this, mediaTransportManager);
            com.pa.lcr.lcp.ApiResult r = ctl.connectManual(ip, port);
            runOnUiThread(() -> {
                if (txtTcpStatus != null) txtTcpStatus.setText("Statut : " + r.msg);
                toast(r.msg);
                refreshKnownTcpList();
            });
            if (r.code == 1) {
                try {
                    String key = MediaTransportManager.tcpKey(ip, port);
                    TransportIo io = mediaTransportManager.getByKey(key);
                    if (io != null && io.isOpen()) {
                        // ✅ FIX : un seul sondage LCP (plus d'appel séparé à
                        // scanRegistersWithIo en plus) — les deux faisaient chacun
                        // leur propre probeAndIdentify sur le MÊME socket, mis en
                        // file sur scanExec (single-thread) : le 1er sondage
                        // (finalize, synchrone dans cette tâche) s'exécutait avant
                        // le 2e (scanRegistersWithIo, tâche mise en file séparément)
                        // — redondant, et le 1er semblait s'interrompre avant la
                        // lecture du serial. Un seul sondage suffit et finalise.
                        finalizeTcpRegisterTab(io, key, txtWifiRegsFound, expectedNode);
                    }
                } catch (Exception ignored) {}
            }
        });
    }

    // ✅ FIX (remplace l'ancien appel à onConfigureMediaActivated, qui devinait
    // le node à 250 par défaut — faux pour un LC3 réel trouvé au node 245).
    //
    // scanRegistersWithIo() détecte volontairement SANS créer de session
    // complète (voir son commentaire "sans créer de session complète") — pour
    // BT/USB, c'est le chauffeur qui confirme ensuite manuellement via le
    // bouton "Node X + Connect" (connectManualWithIo, qui lit le VRAI node,
    // jamais deviné). Pour TCP, la connexion elle-même EST déjà l'action
    // déliberée équivalente — donc on refait ici la même détection
    // (LC3 d'abord, LCR-II en fallback, exactement comme scanRegistersWithIo)
    // puis on finalise directement avec le node réel trouvé, sans deviner.
    //
    // ✅ UN SEUL sondage LCP par appel (plus de scanRegistersWithIo() en double
    // sur le même socket) — logs explicites à chaque étape pour diagnostic.
    //
    // expectedNode : -1 = détection auto (LC3 puis boucle LCR-II, comme avant).
    // Si > 0 (saisi dans le champ "Node :"), connexion DIRECTE à ce node exact —
    // aucune détection, aucune boucle — même principe que connectManualWithIo
    // pour BT/USB (le node est fourni, jamais deviné).
    private void finalizeTcpRegisterTab(TransportIo io, String transportKey, TextView consoleTarget, int expectedNode) {
        final String TAG = "MainActivity";

        // ✅ FIX : si un appel est déjà en cours pour CE transport, on l'ignore
        // plutôt que de laisser deux sondes LC3 se dérouler en même temps
        // sur le même registre (interférence → faux négatif → boucle LCR-II
        // 1..250 inutile, voire onglet erroné).
        if (!tcpFinalizeInProgress.add(transportKey)) {
            android.util.Log.w(TAG, "finalizeTcpRegisterTab: déjà en cours pour " + transportKey + " — appel ignoré");
            return;
        }
        try {
            finalizeTcpRegisterTabLocked(io, transportKey, consoleTarget, expectedNode);
        } finally {
            tcpFinalizeInProgress.remove(transportKey);
        }
    }

    private void finalizeTcpRegisterTabLocked(TransportIo io, String transportKey, TextView consoleTarget, int expectedNode) {
        final String TAG = "MainActivity";
        android.util.Log.i(TAG, "finalizeTcpRegisterTab: début, transportKey=" + transportKey + " expectedNode=" + expectedNode);

        if (io == null || !io.isOpen()) {
            android.util.Log.w(TAG, "finalizeTcpRegisterTab: transport fermé/null, abandon");
            return;
        }

        // ✅ Node explicite fourni : connexion directe, pas de détection.
        if (expectedNode > 0) {
            try {
                // ✅ FIX (12 août 2026, demande Paul — "applique, on perd du
                // temps") — même garde que probeRegisterReadable() : évite un
                // deuxième LcpLink concurrent si une session vit déjà ici.
                DeliveryController dcTcpExistant = RegisterSessionManager.get(this).getController(transportKey, expectedNode);
                if (dcTcpExistant != null && !dcTcpExistant.isStopped()) {
                    android.util.Log.i(TAG, "finalizeTcpRegisterTab: session déjà active pour "
                        + transportKey + " node=" + expectedNode + " — sonde évitée");
                    return;
                }
                LcpLink tmp = new LcpLink(io, expectedNode, 255, true);
                String serial = decodeAz(tmp.opGetField(80, 600));
                if (serial != null && !serial.trim().isEmpty()) {
                    final String serialFinal = serial.trim();
                    // ✅ AJOUTÉ (7 août 2026, demande Paul)
                    String fwTmp;
                    try { fwTmp = tmp.opGetFirmwareVersion(); } catch (Exception ignored4) { fwTmp = null; }
                    final String fwFinal = fwTmp;
                    android.util.Log.i(TAG, "finalizeTcpRegisterTab: node explicite " + expectedNode + " -> serial=" + serialFinal);
                    ui.post(() -> {
                        if (consoleTarget != null) {
                            consoleTarget.setText("Node " + expectedNode + " — serial=" + serialFinal
                                + "  [Firmware (" + (fwFinal != null && !fwFinal.isEmpty() ? fwFinal : "—") + ")] (onglet créé)");
                        }
                        upsertRegisterTabFromScan(transportKey, expectedNode, 255, serialFinal, true);
                        refreshAllTabsMediaStatus();
                    });
                } else {
                    android.util.Log.w(TAG, "finalizeTcpRegisterTab: node explicite " + expectedNode + " -> aucun serial (registre absent à ce node ?)");
                    if (consoleTarget != null) {
                        final String msg = "Node " + expectedNode + " : aucun registre trouvé";
                        ui.post(() -> consoleTarget.setText(msg));
                    }
                }
            } catch (Exception e) {
                android.util.Log.e(TAG, "finalizeTcpRegisterTab: node explicite " + expectedNode + " -> exception: " + safeMsg(e));
                if (consoleTarget != null) {
                    final String msg = "Node " + expectedNode + " : erreur (" + safeMsg(e) + ")";
                    ui.post(() -> consoleTarget.setText(msg));
                }
            }
            return;
        }

        try {
            Lc3Link.RegisterIdentity identity = null;
            try { identity = Lc3Link.probeAndIdentify(io); } catch (Exception e) {
                android.util.Log.w(TAG, "finalizeTcpRegisterTab: probeAndIdentify (LC3) exception: " + safeMsg(e));
            }

            if (identity != null && identity.isLc3) {
                final int node = identity.nodeId > 0 ? identity.nodeId : 250;
                final String serialFixed = identity.serialId;

                // ✅ Le retry sur le placeholder "LC3" vit maintenant DANS
                // Lc3Link.probeAndIdentify() lui-même (mécanisme unique,
                // partagé par tous les appelants) — plus besoin de le refaire
                // ici. Si serialFixed vaut encore "LC3" à ce stade, les deux
                // tentatives internes ont échoué — on rejette proprement.
                android.util.Log.i(TAG, "finalizeTcpRegisterTab: LC3 détecté node=" + node + " serial=" + serialFixed);

                boolean serialValid = serialFixed != null && !serialFixed.trim().isEmpty()
                        && !serialFixed.trim().equals("LC3");

                if (serialValid) {
                    final String serialFinal = serialFixed.trim();
                    // ✅ AJOUTÉ (7 août 2026, demande Paul) — échoue proprement
                    // pour LC3 (pas encore implémenté), affiche "—".
                    String fwTmp2;
                    try {
                        Lc3Link lc3fwTcp = new Lc3Link(io);
                        fwTmp2 = lc3fwTcp.opGetFirmwareVersion();
                    } catch (Exception ignored5) { fwTmp2 = null; }
                    final String fwFinal2 = fwTmp2;
                    // ✅ FIX : sans cet appel, RegisterSessionManager.getOrCreate()
                    // (appelé depuis le thread UI par RegisterTabFragment) ne sait
                    // JAMAIS que ce transport TCP est un LC3 — il retombe sur un
                    // LcpLink générique, et le NET/GROSS live ne se lit pas
                    // correctement (mauvaise sous-classe de protocole).
                    try {
                        RegisterSessionManager.get(getApplicationContext())
                                .markAsLc3Transport(transportKey, serialFinal, node);
                        android.util.Log.i(TAG, "finalizeTcpRegisterTab: markAsLc3Transport(" + transportKey + ") appelé");
                    } catch (Exception e) {
                        android.util.Log.w(TAG, "finalizeTcpRegisterTab: markAsLc3Transport exception: " + safeMsg(e));
                    }
                    ui.post(() -> {
                        if (consoleTarget != null) {
                            consoleTarget.setText("LC3 trouvé — node=" + node + " serial=" + serialFinal
                                + "  [Firmware (" + (fwFinal2 != null && !fwFinal2.isEmpty() ? fwFinal2 : "—") + ")] (onglet créé)");
                        }
                        android.util.Log.i(TAG, "finalizeTcpRegisterTab: appel upsertRegisterTabFromScan(node=" + node + ", serial=" + serialFinal + ")");
                        // ✅ FIX : la version à 5 arguments devine isLc3 en regardant
                        // si un onglet existe déjà — pour un NOUVEL onglet (cas normal
                        // ici), elle suppose systématiquement false, affichant à tort
                        // "[LCR-II]" même quand le registre est un LC3 confirmé.
                        // On passe maintenant isLc3=true explicitement (6 arguments).
                        upsertRegisterTabFromScan(transportKey, node, 255, serialFinal, true, true);
                        refreshAllTabsMediaStatus();
                        android.util.Log.i(TAG, "finalizeTcpRegisterTab: upsertRegisterTabFromScan terminé");
                    });
                } else {
                    android.util.Log.w(TAG, "finalizeTcpRegisterTab: LC3 identifié mais #série illisible (placeholder LC3 persistant après retry), aucun onglet créé");
                    if (consoleTarget != null) ui.post(() -> consoleTarget.setText("LC3 détecté mais #série illisible — relance le scan"));
                }
                return;
            }

            android.util.Log.i(TAG, "finalizeTcpRegisterTab: pas de LC3, boucle LCR-II (node 1..250)");
            // LCR-II — même boucle que scanRegistersWithIo, mais on s'arrête
            // au premier node valide trouvé pour finaliser l'onglet.
            for (int node = 1; node <= 250; node++) {
                try {
                    // ✅ FIX (12 août 2026) — saute directement les nodes
                    // ayant déjà une session vivante, sans créer de LcpLink
                    // concurrent inutile pendant le balayage.
                    DeliveryController dcScanExistant = RegisterSessionManager.get(this).getController(transportKey, node);
                    if (dcScanExistant != null && !dcScanExistant.isStopped()) continue;
                    LcpLink tmp = new LcpLink(io, node, 255, true);
                    String serial = decodeAz(tmp.opGetField(80, 300));
                    if (serial != null && !serial.trim().isEmpty()) {
                        final int nodeFinal = node;
                        final String serialFinal = serial.trim();
                        // ✅ AJOUTÉ (7 août 2026, demande Paul)
                        String fwTmp3;
                        try { fwTmp3 = tmp.opGetFirmwareVersion(); } catch (Exception ignored6) { fwTmp3 = null; }
                        final String fwFinal3 = fwTmp3;
                        android.util.Log.i(TAG, "finalizeTcpRegisterTab: LCR-II trouvé node=" + nodeFinal + " serial=" + serialFinal);
                        ui.post(() -> {
                            if (consoleTarget != null) {
                                consoleTarget.setText("LCR-II trouvé — node=" + nodeFinal + " serial=" + serialFinal
                                    + "  [Firmware (" + (fwFinal3 != null && !fwFinal3.isEmpty() ? fwFinal3 : "—") + ")] (onglet créé)");
                            }
                            upsertRegisterTabFromScan(transportKey, nodeFinal, 255, serialFinal, true, false);
                            refreshAllTabsMediaStatus();
                        });
                        return;
                    }
                } catch (Exception ignored) {}
            }
            android.util.Log.w(TAG, "finalizeTcpRegisterTab: aucun registre LCR-II trouvé (1..250), aucun onglet créé");
            if (consoleTarget != null) ui.post(() -> consoleTarget.setText("Aucun registre trouvé sur ce transport (1..250)"));
        } catch (Exception e) {
            android.util.Log.e(TAG, "finalizeTcpRegisterTab: exception globale: " + safeMsg(e));
        }
    }

    // ✅ Scan réseau (subnet /24) à la recherche du port raw N-Port (4001 défaut).
    // Chaque socket ouvert est enregistré comme transport puis identifié
    // avec la même mécanique que le scan USB/BT.
    private void scanWifiRegisters() {
        // ✅ Le port n'est plus figé à 4001 — on lit le champ port déjà présent
        // dans l'UI (edtTcpPort), qui sert maintenant à la fois à la connexion
        // manuelle ET au scan réseau. Un N-Port peut être configuré sur
        // n'importe quel port TCP (ex: 5002) selon l'installation.
        String portStr = (edtTcpPort != null && edtTcpPort.getText() != null)
                ? edtTcpPort.getText().toString().trim() : "";
        final int scanPort;
        if (portStr.isEmpty()) {
            scanPort = com.pa.lcr.lcp.api.WifiRegisterScanController.DEFAULT_RAW_PORT;
        } else {
            int parsed;
            try { parsed = Integer.parseInt(portStr); }
            catch (NumberFormatException e) { toast("TCP: port invalide"); return; }
            scanPort = parsed;
        }

        if (btnScanWifiRegs != null) btnScanWifiRegs.setEnabled(false);
        if (txtWifiRegsFound != null) txtWifiRegsFound.setText("Scan réseau en cours (1..254, port " + scanPort + ")...");

        scanExec.execute(() -> {
            com.pa.lcr.lcp.api.WifiRegisterScanController ctl =
                    new com.pa.lcr.lcp.api.WifiRegisterScanController(this, mediaTransportManager);
            com.pa.lcr.lcp.ApiResult r = ctl.scanSubnet(scanPort);

            runOnUiThread(() -> {
                if (txtWifiRegsFound != null) txtWifiRegsFound.setText(r.msg);
                if (btnScanWifiRegs != null) btnScanWifiRegs.setEnabled(true);
                toast(r.msg);
                refreshKnownTcpList();
                refreshDetectedSubnet();
            });

            // Identification des nodes sur chaque transport TCP découvert
            // — un même socket (un même port) peut révéler PLUSIEURS registres
            // (bus RS-485 multi-point). Un seul sondage par transport
            // (finalizeTcpRegisterTab), plus de scanRegistersWithIo() en double.
            if (mediaTransportManager != null) {
                try {
                    for (TransportSnapshot s : mediaTransportManager.listSnapshots()) {
                        if (s == null || s.key == null) continue;
                        if (!s.key.toUpperCase().startsWith("TCP:")) continue;
                        if (s.status == TransportStatus.DISCONNECTED || s.status == TransportStatus.ERROR) continue;
                        TransportIo io = mediaTransportManager.getByKey(s.key);
                        if (io == null || !io.isOpen()) continue;
                        finalizeTcpRegisterTab(io, s.key, txtWifiRegsFound, -1);
                    }
                } catch (Exception ignored) {}
            }
        });
    }

    // ✅ Reconstruit la liste des N-Port connus (containerKnownTcp) — même
    // principe que les "appareils appairés" BT : une ligne par appareil déjà
    // vu, avec son propre bouton Connect, pour éviter de retaper l'IP.
    private void refreshKnownTcpList() {
        if (containerKnownTcp == null) return;
        scanExec.execute(() -> {
            org.json.JSONArray known;
            try {
                com.pa.lcr.lcp.storage.KnownTcpDeviceStore store =
                        new com.pa.lcr.lcp.storage.KnownTcpDeviceStore(this);
                known = store.listKnown();
            } catch (Exception e) {
                known = new org.json.JSONArray();
            }
            final org.json.JSONArray knownFinal = known;
            runOnUiThread(() -> buildKnownTcpRows(knownFinal));
        });
    }

    // ✅ Peuple txtTcpSubnetDetected avec le sous-réseau Wi-Fi réel de la
    // tablette (format xxx.xxx.xxx.xxx), demandé pour la case verte TCP.
    private void refreshDetectedSubnet() {
        if (txtTcpSubnetDetected == null) return;
        scanExec.execute(() -> {
            String subnet;
            try {
                com.pa.lcr.lcp.api.WifiRegisterScanController ctl =
                        new com.pa.lcr.lcp.api.WifiRegisterScanController(this, mediaTransportManager);
                subnet = ctl.detectSubnet();
            } catch (Exception e) {
                subnet = null;
            }
            final String subnetFinal = subnet;
            runOnUiThread(() -> {
                if (txtTcpSubnetDetected != null) {
                    txtTcpSubnetDetected.setText("Sous-réseau : " + (subnetFinal != null ? subnetFinal : "indisponible (Wi-Fi désactivé ?)"));
                }
            });
        });
    }

    private void buildKnownTcpRows(org.json.JSONArray known) {
        if (containerKnownTcp == null) return;
        containerKnownTcp.removeAllViews();

        if (known == null || known.length() == 0) {
            TextView empty = new TextView(this);
            empty.setText("(aucun N-Port mémorisé pour l'instant)");
            empty.setTextSize(11f);
            empty.setTextColor(0xFF888888);
            containerKnownTcp.addView(empty);
            return;
        }

        for (int i = 0; i < known.length(); i++) {
            try {
                org.json.JSONObject o = known.getJSONObject(i);
                final String ip = o.getString("ip");
                final int port = o.getInt("port");
                String serialId = o.isNull("serial_id") ? null : o.optString("serial_id", null);

                android.widget.LinearLayout row = new android.widget.LinearLayout(this);
                row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                int padPx = (int) (6 * getResources().getDisplayMetrics().density);
                row.setPadding(padPx, padPx, padPx, padPx);
                row.setBackgroundColor(0xFF0B6623); // même vert que les cases manuelles BT/USB

                TextView label = new TextView(this);
                String txt = ip + ":" + port + (serialId != null ? "  (#" + serialId + ")" : "");
                label.setText(txt);
                label.setTextColor(0xFFFFFFFF);
                label.setTextSize(12f);
                android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                        0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                row.addView(label, lp);

                Button btn = new Button(this);
                btn.setText("Connect");
                btn.setTextColor(0xFFFFFFFF);
                btn.setOnClickListener(v -> connectTcpTo(ip, port));
                row.addView(btn);

                android.widget.LinearLayout.LayoutParams rowLp = new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
                rowLp.setMargins(0, 0, 0, (int) (4 * getResources().getDisplayMetrics().density));
                containerKnownTcp.addView(row, rowLp);
            } catch (Exception ignored) {}
        }
    }

    private void scanRegistersBtOnlyLegacy() {
        if (lastBtMac == null || lastBtMac.trim().isEmpty()) {
            logUi(null, "Scan BT registres: aucun BT connecté.");
            return;
        }
        TransportIo io = null;
        try {
            String key = MediaTransportManager.btKey(lastBtMac);
            if (mediaTransportManager != null) {
                io = mediaTransportManager.getByKey(key);

            }
        } catch (Exception ignored) {}
        if (io == null || !io.isOpen()) {
            logUi(null, "Scan BT registres: BT non prêt. Faire Connect BT.");
            toast("Scan BT registres: BT non prêt");
            return;
        }
        ensureActiveTransport(io.getKey(), "SCAN_BT");
 scanRegistersWithIo(io, io.getKey(), txtBtRegsFound);
    }

    private void scanRegistersWithIo(TransportIo io, String transportKey, TextView target) {
        if (io == null || !io.isOpen()) return;
        final String tk = (transportKey != null ? transportKey : io.getKey());
        final String mediaShort = mediaShortFromTransportKey(tk);

        logUi(null, "Scan registres (" + mediaShort + ") demandé");

        // disable buttons during scan (best-effort)
        try { if ("USB".equalsIgnoreCase(mediaShort) && btnScanUsbRegs != null) btnScanUsbRegs.setEnabled(false); } catch (Exception ignored) {}
        try { if ("BT".equalsIgnoreCase(mediaShort) && btnScanBtRegs != null) btnScanBtRegs.setEnabled(false); } catch (Exception ignored) {}

       if (target != null) ui.post(() -> target.setText("Scan en cours... (" + mediaShort + ")"));

        final TransportIo ioFinal = io;
        scanExec.execute(() -> {
            final long scanStartedMs = System.currentTimeMillis();
            LinkedHashMap<Integer, NodeScanItem> found = new LinkedHashMap<>();
            final int T28 = 300;
            final int TF = 300;

            // APRÈS — LC3 d'abord, LCR-II en fallback
            Lc3Link.RegisterIdentity identity = null;
            try { identity = Lc3Link.probeAndIdentify(ioFinal); } catch (Exception ignored) {}

            if (identity != null && identity.isLc3) {
                // LC3 détecté — pas de boucle node
                int    lc3Node  = identity.nodeId > 0 ? identity.nodeId : 250;
                String serialId = identity.serialId;
                // ✅ Le retry sur le placeholder "LC3" vit maintenant DANS
                // Lc3Link.probeAndIdentify() lui-même — mécanisme unique
                // partagé par tous les appelants (RegisterSessionManager,
                // finalizeTcpRegisterTab, ici). Plus besoin de le refaire.
                String ticketNo = "";
                try {
                    Lc3Link lc3tmp = new Lc3Link(ioFinal);
                    ticketNo = u32beDec(lc3tmp.opGetField(23, 3000));
                } catch (Exception ignored) {}
                NodeScanItem lc3Item = new NodeScanItem(
                    lc3Node, serialId, ticketNo,
                    false, false, false, false, true
                );
                // ✅ AJOUTÉ (7 août 2026, demande Paul) — Lc3Link n'a pas
                // encore d'implémentation réelle (voir commentaire honnête
                // dans Lc3Link.opGetFirmwareVersion) — échoue proprement,
                // affiche "—" plutôt qu'une valeur LCR-II erronée.
                try {
                    Lc3Link lc3fw = new Lc3Link(ioFinal);
                    lc3Item.firmware = lc3fw.opGetFirmwareVersion();
                } catch (Exception ignored3) { lc3Item.firmware = null; }
                found.put(lc3Node, lc3Item);
                android.util.Log.i("MainActivity", "Scan LC3: node=" + lc3Node
                        + " serial=" + serialId);
                // Pré-populer knownLc3TransportKeys sans créer de session complète

                try {
                    RegisterSessionManager sm = RegisterSessionManager.get(getApplicationContext());
                    sm.bindExpectedSerial(lc3Node, serialId);
                    sm.markAsLc3Transport(tk, serialId, lc3Node);
                } catch (Exception ignored) {}

            } else {
                // LCR-II — boucle classique
                for (int node = 1; node <= 250; node++) {
                    try {
                        // ✅ FIX (12 août 2026) — même garde, saute les nodes
                        // ayant déjà une session vivante.
                        DeliveryController dcScanExistant2 = RegisterSessionManager.get(this).getController(tk, node);
                        if (dcScanExistant2 != null && !dcScanExistant2.isStopped()) continue;
                        LcpLink tmp = new LcpLink(ioFinal, node, 255, true);
                        int[] ds = tmp.opDeliveryStatus(T28);
                        int delCode = ds[1];
                        boolean ticketPending  = (delCode & 0x0001) != 0;
                        boolean flowActive     = (delCode & 0x0004) != 0;
                        boolean deliveryActive = (delCode & 0x0008) != 0;
                        String serialId = decodeAz(tmp.opGetField(80, TF));
                        String ticketNo = u32beDec(tmp.opGetField(23, TF));
                        if (serialId != null && !serialId.trim().isEmpty()) {
                            NodeScanItem item = new NodeScanItem(
                                node, serialId, ticketNo,
                                ticketPending, deliveryActive, flowActive, false
                            );
                            // ✅ AJOUTÉ (7 août 2026, demande Paul — "va me
                            // chercher aussi le firmware, affiche-le moi
                            // entre [Firmware ()] dans chacun des tests
                            // USB, BT et TCP") — réutilise le même LcpLink
                            // temporaire déjà ouvert pour ce node, pas de
                            // sonde séparée.
                            try { item.firmware = tmp.opGetFirmwareVersion(); }
                            catch (Exception ignored2) { item.firmware = null; }
                            found.put(node, item);
                        }
                    } catch (Exception ignored) {}
                }
            }

            final long scanFinishedMs = System.currentTimeMillis();
            persistScanEvents(scanStartedMs, scanFinishedMs, found);

            ui.post(() -> {
                try {
                    nodeItems.clear();
                    nodeItems.addAll(found.values());

                    if (target != null) {
                        if (found.isEmpty()) {
                         ui.post(() -> target.setText("(aucun registre trouvé)\n" + mediaShort));
                        } else {
                            StringBuilder sb = new StringBuilder();
                            sb.append(mediaShort).append(" — ").append(found.size()).append(" registre(s)\n");
                            for (NodeScanItem it : found.values()) {
                                if (it == null) continue;
                                sb.append("Serial=").append(safeSerial(it.serialId))
                                  .append("  Node=").append(it.lcrnode)
                                  .append("  TO=").append(it.lcrnode)
                                  .append("  From=255")
                                  .append("  [Firmware (").append(it.firmware != null && !it.firmware.isEmpty() ? it.firmware : "—").append(")]")
                                  .append("\n");
                            }

                           final String result = sb.toString().trim();
                           ui.post(() -> target.setText(result));

                        }
                    }

                    if (!found.isEmpty()) {
                        boolean focused = false;
                        for (NodeScanItem it : found.values()) {
                            if (it == null) continue;
                            boolean focus = false;
                            if (!focused && it.lcrnode == 250) focus = true;
                            upsertRegisterTabFromScan(tk, it.lcrnode, 255, it.serialId, focus, it.isLc3);
                            if (focus) focused = true;
                        }
                        if (!focused) {
                            NodeScanItem first = found.values().iterator().next();
                            if (first != null) upsertRegisterTabFromScan(tk, first.lcrnode, 255, first.serialId, true, first.isLc3);
                        }
                    }
                } finally {
                    try { if ("USB".equalsIgnoreCase(mediaShort) && btnScanUsbRegs != null) btnScanUsbRegs.setEnabled(true); } catch (Exception ignored) {}
                    try { if ("BT".equalsIgnoreCase(mediaShort) && btnScanBtRegs != null) btnScanBtRegs.setEnabled(true); } catch (Exception ignored) {}
                    updateNodesStatusUi();
                }
            });
        });
    }







    /**
     * ✅ Option 2 + Option 5:
     * - SCAN_NODE_DETECTED: only for nodes truly detected
     * - SCAN_COMPLETED: always once at end (even if found_count==0)
     */
    private void persistScanEvents(long scanStartedMs, long scanFinishedMs, Map<Integer, NodeScanItem> found) {
        if (deliveryStore == null) return;
        final long durationMs = Math.max(0L, scanFinishedMs - scanStartedMs);
        final int foundCount = (found != null) ? found.size() : 0;

        // 1) Per-node detected events (ONLY if found)
        if (found != null && !found.isEmpty()) {
            for (NodeScanItem it : found.values()) {
                if (it == null) continue;
                if (it.serialId == null || it.serialId.trim().isEmpty()) continue;

                long detectedMs = System.currentTimeMillis();
            String tno = (it.ticketNo != null && !it.ticketNo.trim().isEmpty()) ? it.ticketNo.trim() : ("SCAN-" + scanStartedMs + "-N" + it.lcrnode);
            JSONObject data = new JSONObject();
                try {
                    data.put("event_type", "SCAN_NODE_DETECTED");
                    data.put("node", it.lcrnode);
                    data.put("from", 255);
                    data.put("scan_started_ms", scanStartedMs);
                    data.put("detected_ms", detectedMs);
                    data.put("scan_finished_ms", scanFinishedMs);
                    data.put("duration_ms", durationMs);
                    data.put("serial_id", it.serialId);
                    data.put("ticket_no", it.ticketNo);
                data.put("ticket_key", tno);
                    data.put("ticketPending", it.ticketPending ? 1 : 0);
                    data.put("deliveryActive", it.deliveryActive ? 1 : 0);
                    data.put("flowActive", it.flowActive ? 1 : 0);
                } catch (Exception ignored) {}

                deliveryStore.upsertSummaryAsync(
                        it.serialId,
                        tno,
                        null,
                        "NODE_DETECTED_SCAN",
                        DeliveryLogStore.SOURCE_UI,
                        null,
                        null,
                        null
        );

        deliveryStore.openAttemptAsync(it.serialId, tno, DeliveryLogStore.SOURCE_UI, null, attemptId -> {
                    deliveryStore.addEventAsync(attemptId, DeliveryLogStore.LEVEL_INFO,
                            "SCAN_NODE_DETECTED",
"Scan registres: node détecté",
                            data.toString());
                    deliveryStore.closeAttemptAsync(attemptId, "SEEN", data.toString(), null);
                });
            }
        }

        // 2) Completion event (ALWAYS)
        final String scanSerial = "__SCAN__";
        final String scanTicket = "SCAN-" + scanStartedMs;
        final String scanState = "SCAN_COMPLETED";

        JSONObject summary = new JSONObject();
        try {
            summary.put("event_type", "SCAN_COMPLETED");
            summary.put("scan_started_ms", scanStartedMs);
            summary.put("scan_finished_ms", scanFinishedMs);
            summary.put("duration_ms", durationMs);
            summary.put("found_count", foundCount);

            JSONArray nodes = new JSONArray();
            if (found != null) {
                int k = 0;
                for (Integer n : found.keySet()) {
                    if (n == null) continue;
                    nodes.put(n.intValue());
                    if (++k >= 50) break;
                }
            }
            summary.put("nodes", nodes);
            summary.put("nodes_truncated", (foundCount > 50) ? 1 : 0);
        } catch (Exception ignored) {}

        deliveryStore.upsertSummaryAsync(
                scanSerial,
                scanTicket,
                null,
                scanState,
                DeliveryLogStore.SOURCE_UI,
                null,
                null,
                null
        );

        deliveryStore.openAttemptAsync(scanSerial, scanTicket, DeliveryLogStore.SOURCE_UI, null, attemptId -> {
            deliveryStore.addEventAsync(attemptId, DeliveryLogStore.LEVEL_INFO,
                    "SCAN_COMPLETED",
                    (foundCount == 0)
                            ? "Scan registres terminé: aucun node détecté"
                            : ("Scan registres terminé: " + foundCount + " node(s) détecté(s)"),
                    summary.toString());
            deliveryStore.closeAttemptAsync(attemptId, "DONE", summary.toString(), null);
        });
    }

    // -------------------------
    // Helpers decode
    // -------------------------
    private static String decodeAz(byte[] b) {
        if (b == null || b.length == 0) return "";
        String s = new String(b, StandardCharsets.UTF_8);
        int nul = s.indexOf('\0');
        if (nul >= 0) s = s.substring(0, nul);
        return s.trim();
    }

    private static String u32beDec(byte[] be4) {
        if (be4 == null || be4.length < 4) return "";
        long u = ((be4[0] & 0xFFL) << 24)
                | ((be4[1] & 0xFFL) << 16)
                | ((be4[2] & 0xFFL) << 8)
                | (be4[3] & 0xFFL);
        return String.valueOf(u & 0xFFFFFFFFL);
    }

    private static final class NodeScanItem {
        final int lcrnode;
        final String serialId;
        String qtySuffix; // " | N=.. G=.."
        // ✅ AJOUTÉ (7 août 2026, demande Paul — "va me chercher aussi le
        // firmware, affiche-le moi entre [Firmware ()] dans chacun des
        // tests USB, BT et TCP")
        String firmware;
        final String ticketNo;
        final boolean ticketPending;
        final boolean deliveryActive;
        final boolean flowActive;
        final boolean isDefault;
        final boolean isLc3;

        NodeScanItem(int lcrnode, String serialId, String ticketNo,
                     boolean ticketPending, boolean deliveryActive, boolean flowActive, boolean isDefault) {
            this(lcrnode, serialId, ticketNo, ticketPending, deliveryActive, flowActive, isDefault, false);
        }

        NodeScanItem(int lcrnode, String serialId, String ticketNo,
                     boolean ticketPending, boolean deliveryActive, boolean flowActive, boolean isDefault, boolean isLc3) {
            this.lcrnode = lcrnode;
            this.serialId = serialId;
            this.ticketNo = ticketNo;
            this.ticketPending = ticketPending;
            this.deliveryActive = deliveryActive;
            this.flowActive = flowActive;
            this.isDefault = isDefault;
            this.isLc3 = isLc3;
        }

        static NodeScanItem default250() { return new NodeScanItem(250, "", "", false, false, false, true); }

        NodeScanItem asDefault() {
            return new NodeScanItem(lcrnode, serialId, ticketNo, ticketPending, deliveryActive, flowActive, true, isLc3);
        }

        @Override public String toString() {
            String base = (isDefault ? "Défaut " : "") + lcrnode;
            String sid = (serialId == null || serialId.isEmpty()) ? "serial=—" : ("serial=" + serialId);
            String tno = (ticketNo == null || ticketNo.isEmpty()) ? "ticket=—" : ("ticket=" + ticketNo);
            String pend = "pending=" + (ticketPending ? "1" : "0");
            String act = "active=" + (deliveryActive ? "1" : "0");
            return base + " — " + sid + " — " + tno + " — " + pend + " — " + act;
        }
    }

    // =========================
    // USB
    // =========================
    
    // =========================
    // ✅ USB reset (detach/replug)
    // =========================
    private void resetUsbState(String reason) {
        try { logUi(null, "USB reset: " + (reason != null ? reason : "-")); } catch (Exception ignored) {}
        try { if (usbPort != null) usbPort.close(); } catch (Exception ignored) {}
        usbPort = null;
        try { UsbSession.clear(); } catch (Exception ignored) {}
    }

private void scanUsb() {
        usbDevices.clear();
        usbDevices.addAll(usbManager.getDeviceList().values());
        logUi(null, "Scan USB: " + usbDevices.size() + " périphérique(s)");

        List<String> labels = new ArrayList<>();
        for (UsbDevice d : usbDevices) {
            String m = d.getManufacturerName();
            String p = d.getProductName();
            if (m == null) m = "Unknown";
            if (p == null) p = "Device";
            labels.add(m + " - " + p);
            logUi(null, String.format(Locale.ROOT, " - %s - %s (VID=%04X PID=%04X)", m, p, d.getVendorId(), d.getProductId()));
        }

        spnUsbDevices.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, labels));
    }

    private void openSelectedUsb() {
        logMedia1("USB Open/Ping");

        // ✅ Replug: reset du port stale avant toute logique
        try {
            if (UsbSession.getPort() == null && usbPort != null) {
                try { usbPort.close(); } catch (Exception ignored) {}
                usbPort = null;
            }
        } catch (Exception ignored) {}

        // ✅ Si liste USB vide, rescanner
        try { if (usbDevices != null && usbDevices.isEmpty()) scanUsb(); } catch (Exception ignored) {}


        UsbSerialPort sessionPort = UsbSession.getPort();
        if (sessionPort != null) {
            if (usbPort == null) usbPort = sessionPort;
            logUi(null, "USB déjà prêt (UsbSession port déjà ouvert)");
            logMedia1("USB Open/Ping: déjà prêt");
            return;
        }

        if (usbPort != null) {
            logUi(null, "USB déjà prêt (port déjà ouvert)");
            UsbDevice dev = (usbDevices.isEmpty() ? null : getSelectedUsbDeviceSafe());
            if (dev != null) UsbSession.set(dev, usbPort);
            logMedia1("USB Open/Ping: déjà prêt");
            return;
        }

        UsbDevice dev = getSelectedUsbDeviceSafe();
        if (dev == null) {
            logUi(null, "Aucun périphérique USB sélectionné");
            logMedia1("USB Open/Ping: ÉCHEC");
            return;
        }

        if (!usbManager.hasPermission(dev)) {
            PendingIntent pi = PendingIntent.getBroadcast(
                    this, 0, new Intent(ACTION_USB_PERMISSION),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE
            );
                        usbManager.requestPermission(dev, pi);
            logUi(null, "Permission USB demandée");
            logMedia1("USB Open/Ping: permission requise");
            return;
        }

        UsbSerialDriver driver = UsbSerialProber.getDefaultProber().probeDevice(dev);
        if (driver == null) {
            logUi(null, "Driver USB série introuvable");
            logMedia1("USB Open/Ping: ÉCHEC");
            return;
        }

        try {
            UsbDeviceConnection conn = usbManager.openDevice(dev);
            UsbSerialPort port = driver.getPorts().get(0);
            port.open(conn);
            // ✅ FIX CRITIQUE (10 août 2026, demande Paul — confirmé par les
            // bancs d'essai Python indépendants (lcr_bench.py) faits plus tôt
            // aujourd'hui : 19200 bauds, validé empiriquement, PAS 9600.
            // 🔧 TODO (10 août 2026, demande Paul) — dette technique : cette
            // valeur est codée en dur ICI et séparément dans UsbReceiver.java
            // (deux points d'entrée d'ouverture USB, aucune source partagée).
            // Amélioration à faire : centraliser en une seule constante
            // partagée (ex. une méthode statique commune) pour qu'un futur
            // changement de vitesse ne puisse plus désynchroniser les deux
            // chemins par oubli.
            port.setParameters(com.pa.lcr.lcp.transport.MediaTransportManager.USB_BAUD, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
            try { port.purgeHwBuffers(true, true); } catch (Exception ignoredPurge) {}
            usbPort = port;
            UsbSession.set(dev, port);
            // ✅ Publish USB ready (requis pour Scan registres USB via MediaTransportManager)
            try {
                if (mediaTransportManager != null) {
                    mediaTransportManager.onUsbReady(dev, usbPort, "USB prêt (OpenSelectedUsb)");
                // ✅ CONFIGURE: média activé -> rebind tab sur USB
                onConfigureMediaActivated(MediaTransportManager.KEY_USB, "USB_READY");
                }
            } catch (Exception ignored) {}
            logUi(null, "USB prêt");
            logMedia1("USB Open/Ping: OK");
        } catch (Exception e) {
            logErr(null, "Open USB ERR: " + safeMsg(e));
            try { if (usbPort != null) usbPort.close(); } catch (Exception ignored) {}
            usbPort = null;
            try { UsbSession.clear(); } catch (Exception ignored) {}
            logMedia1("USB Open/Ping: ÉCHEC");
        }
    }

    private UsbDevice getSelectedUsbDeviceSafe() {
        try {
            int idx = spnUsbDevices.getSelectedItemPosition();
            if (idx < 0 || idx >= usbDevices.size()) return null;
            return usbDevices.get(idx);
        } catch (Exception e) {
            return null;
        }
    }

    public void onUsbPortReady(UsbSerialPort port) {
        if (port == null) return;

        // ✅ Si usbPort stale (fermé ou différent du nouveau) → remplacer
        if (usbPort != null && usbPort != port) {
            boolean stale = false;
            try { stale = !usbPort.isOpen(); } catch (Exception e) { stale = true; }
            if (stale) {
                try { usbPort.close(); } catch (Exception ignore) {}
                usbPort = null;
                logUi(null, "USB: port stale remplacé");
            }
        }

        if (usbPort != null) {
            // Port valide déjà ouvert — fermer le doublon
            try { port.close(); } catch (Exception ignore) {}
            return;
        }

        usbPort = port;
        logUi(null, "USB prêt (receiver)");

        // ✅ Option A: publish USB ready
        try {
            if (mediaTransportManager != null) {
                mediaTransportManager.onUsbReady(null, usbPort, "USB prêt (MainActivity)");
                // ✅ CONFIGURE: média activé -> rebind tab sur USB
                onConfigureMediaActivated(MediaTransportManager.KEY_USB, "USB_READY_RX");
            }
        } catch (Exception ignored) {}

        logMedia1("USB Ready");
    }

    public void onUsbDetached() {
        logUi(null, "USB détaché");
        // ✅ Option A: publish USB detached
        try {
            if (mediaTransportManager != null) {
                mediaTransportManager.onUsbDetached("USB detached");
            }
        } catch (Exception ignored) {}
        logMedia1("USB Detached");

        try { UsbSession.clear(); } catch (Exception ignore) {}
        //stopApiServer("USB detached");

        // ✅ FIX (7 août 2026, demande Paul — "je pars du BT pour arriver
        // avec USB [fluide], si je pars du USB pour BT, j'ai le tab par
        // défaut qui arrive") — trouvé l'asymétrie exacte : btDisconnect()
        // (juste en dessous) ne détruit JAMAIS le tab BT à la déconnexion —
        // il le marque juste "(OFF)", données et fragment intacts, prêt à
        // être migré en douceur dès qu'un autre transport arrive. Ici,
        // onUsbDetached() détruisait le tab USB IMMÉDIATEMENT — laissant une
        // fenêtre sans aucun tab, où la reconnexion auto pouvait tomber sur
        // le placeholder générique "unknown" si la sonde BT n'avait pas
        // encore fini. Corrigé pour suivre EXACTEMENT le même patron que
        // btDisconnect() — marquer "(OFF)", jamais détruire ici.
        try {
            ArrayList<String> toMarkOff = new ArrayList<>();
            synchronized (tabsByKey) {
                for (Map.Entry<String, TabSpec> e : tabsByKey.entrySet()) {
                    if (e == null) continue;
                    TabSpec s = e.getValue();
                    if (s == null) continue;
                    String mShort = (s.mediaShort != null) ? s.mediaShort : mediaShortFromTransportKey(s.transportKey);
                    if ("USB".equalsIgnoreCase(mShort)) toMarkOff.add(e.getKey());
                }
            }
            for (String k : toMarkOff) {
                TabSpec s = tabsByKey.get(k);
                if (s == null) continue;
                updateRegisterTabLabel(k,
                    tabLabelOf("USB(OFF)", s.node, s.serialId, s.isLc3)
                    + (s.qtySuffix != null ? s.qtySuffix : ""));
                if (s.serialId != null && !s.serialId.trim().isEmpty()) {
                    lastKnownSerialUsb = s.serialId;
                    lastKnownNodeUsb = s.node;
                }
            }
        } catch (Exception ignored) {}

        // ✅ CORRIGÉ (14 août 2026, demande Paul — "on doit chercher le
        // registre au travers de tous les média candidats") — sondait
        // seulement USB. Réutilise probeKnownTransportsForLostRegister()
        // (déjà construite plus tôt aujourd'hui) — couvre USB + tous les BT
        // appairés + tous les TCP connus, pas juste le transport qui vient
        // de se détacher. Le fait de partir précisément de "média détaché"
        // (peu importe lequel) plutôt que "USB détaché" a du sens
        // seulement si la recherche qui suit couvre vraiment tous les
        // candidats, pas un seul.
        try {
            android.view.View root = findViewById(android.R.id.content);
            if (root != null) {
                final String serialPourRecherche = lastKnownSerialUsb;
                final int nodePourRecherche = lastKnownNodeUsb;
                com.google.android.material.snackbar.Snackbar.make(root,
                        "Média détaché ou non-disponible — reconnecter le registre?",
                        com.google.android.material.snackbar.Snackbar.LENGTH_LONG)
                    .setAction("Connecter", v -> {
                        if (serialPourRecherche == null || serialPourRecherche.trim().isEmpty()) {
                            android.widget.Toast.makeText(this,
                                    "#série inconnu — impossible de chercher automatiquement",
                                    android.widget.Toast.LENGTH_SHORT).show();
                            return;
                        }
                        probeKnownTransportsForLostRegister(serialPourRecherche, nodePourRecherche, "USB");
                    })
                    .show();
            }
        } catch (Exception ignored) {}

        usbPort = null;
        updateMediaStatusUi();
        updateNodesStatusUi();
    }


    // =========================
    // API Server
    // =========================
    // ⚠️ LEGACY — 3 août 2026 : cette instance locale d'ApiServer, créée par
    // ce bouton, était SÉPARÉE du vrai service permanent LcrHttpService
    // (démarré au onCreate() / au boot). Le statut/URL affiché dans l'onglet
    // API reflétait ce doublon (souvent en conflit de port 8765) et non le
    // service réellement actif en continu sur le camion.
    // Neutralisé volontairement (no-op) — à retirer complètement plus tard.
    // Le statut réel est maintenant lu directement depuis LcrHttpService
    // (voir refreshApiStatus()).
    private void startApiServer() {
        logApi(null, "[API] Bouton legacy désactivé — le service réel LcrHttpService tourne déjà en continu");
        refreshApiStatus();
    }

    // ✅ Quit — bouton header (haut droit). Confirme avant de fermer car
    // l'APK tourne normalement en continu sur les tablettes camion
    // (LcrBootReceiver la relance au boot) : une fermeture accidentelle
    // interromprait le service HTTP local utilisé par Field Service Mobile.
    // ✅ Compatibilité Android 9-15 (API 28-35) : finish() et
    // Process.killProcess() sont des API stables depuis l'API 16 — aucune
    // branche SDK_INT nécessaire ici.
    /** Écran simplifié : le bouton « Quitter » (le bouton Quit de la barre du haut est caché). */
    public void confirmQuitPourSimplifie() { confirmQuit(); }
    public void confirmRestartPourSimplifie() { confirmRestart(); }

    /** Redemarrage direct (la confirmation a deja ete donnee) — changement d'environnement depuis l'ecran simplifie. */
    public void redemarrerSansConfirmationPourSimplifie() { restartApp(); }

    private void confirmRestart() {
        new androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Redémarrer l'application")
            .setMessage("Filgo Registre va se fermer puis se rouvrir.\n\n"
                + "Une livraison en cours sur le registre continue : elle sera reprise à la réouverture.")
            .setPositiveButton("Redémarrer", (dialog, which) -> restartApp())
            .setNegativeButton("Annuler", null)
            .show();
    }

    private void restartApp() {
        try { logUi(null, "[REDÉMARRAGE] demandé par appui long sur le bouton power"); } catch (Exception ignored) {}
        try { stopService(new android.content.Intent(this, LcrHttpService.class)); } catch (Exception ignored) {}
        try { UsbSession.clear(); } catch (Exception ignored) {}
        try {
            android.content.Intent intent = getPackageManager().getLaunchIntentForPackage(getPackageName());
            if (intent != null) {
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP | android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            }
        } catch (Exception e) {
            android.util.Log.e("MainActivity", "restartApp ERR: " + e.getMessage());
        }
        ui.postDelayed(() -> android.os.Process.killProcess(android.os.Process.myPid()), 400);
    }

    private void confirmQuit() {
        new androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Quitter l'application")
            .setMessage("Fermer Filgo Registre ? Le service local (API/Field Service) sera arrêté.")
            .setPositiveButton("Quitter", (dialog, which) -> quitApp())
            .setNegativeButton("Annuler", null)
            .show();
    }

    private void quitApp() {
        try { stopApiServer("Quit button"); } catch (Exception ignored) {}
        try {
            android.content.Intent svcIntent = new android.content.Intent(this, LcrHttpService.class);
            stopService(svcIntent);
        } catch (Exception ignored) {}
        try { UsbSession.clear(); } catch (Exception ignored) {}
        try {
            if (mediaTransportManager != null) mediaTransportManager.clearActiveIfMatches(
                mediaTransportManager.getActiveKey());
        } catch (Exception ignored) {}
        // ✅ FIX : finishAffinity() fermait TOUTE la tâche Android — y compris
        // Field Service Mobile, puisque MainActivity partage délibérément sa
        // tâche via android:taskAffinity="com.microsoft.crm.crmphone.fieldServices"
        // (transition fluide voulue pour le deep link). finish() ne ferme QUE
        // notre propre Activity — Field Service Mobile reste ouvert en dessous.
        finish();
        // ✅ Léger délai avant killProcess() pour laisser la transition visuelle
        // de finish() se terminer proprement (évite un flash noir à l'écran).
        ui.postDelayed(() -> android.os.Process.killProcess(android.os.Process.myPid()), 300);
    }

    // ⚠️ LEGACY — voir startApiServer(). Ne touche plus à l'instance locale
    // apiServer (conservée nulle). quitApp() continue d'appeler cette méthode
    // par sécurité mais elle est désormais un no-op sur le plan fonctionnel ;
    // l'arrêt réel du service se fait via stopService(LcrHttpService) ailleurs
    // dans quitApp().
    private void stopApiServer(String reason) {
        logApi(null, "[API] Bouton/appel legacy STOP (" + reason + ") — no-op, voir LcrHttpService");
        apiServer = null;
        refreshApiStatus();
    }

    // ✅ TEST SSL — appel HttpsURLConnection interne vers notre propre serveur
    private void testSslPing() {
        new Thread(() -> {
            String result;
            try {
                // Utiliser le même SSLSocketFactory que LcrBridge (lcr_local.crt depuis res/raw)
                java.security.cert.CertificateFactory cf = java.security.cert.CertificateFactory.getInstance("X.509");
                java.io.InputStream caInput = getResources().openRawResource(R.raw.lcr_local);
                java.security.cert.Certificate ca = cf.generateCertificate(caInput);
                caInput.close();

                java.security.KeyStore ks = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType());
                ks.load(null, null);
                ks.setCertificateEntry("lcr_local", ca);

                javax.net.ssl.TrustManagerFactory tmf = javax.net.ssl.TrustManagerFactory.getInstance(
                    javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
                tmf.init(ks);

                javax.net.ssl.SSLContext sslCtx = javax.net.ssl.SSLContext.getInstance("TLS");
                sslCtx.init(null, tmf.getTrustManagers(), null);

                java.net.URL url = new java.net.URL("https://127.0.0.1:" + API_PORT + "/v1/ping");
                javax.net.ssl.HttpsURLConnection conn = (javax.net.ssl.HttpsURLConnection) url.openConnection();
                conn.setSSLSocketFactory(sslCtx.getSocketFactory());
                conn.setConnectTimeout(3000);
                conn.setReadTimeout(3000);
                conn.setRequestMethod("GET");
                int code = conn.getResponseCode();
                java.io.InputStream is = conn.getInputStream();
                byte[] buf = new byte[1024];
                int n = is.read(buf);
                String body = new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8);
                conn.disconnect();
                result = "✅ SSL OK — HTTP " + code + " — " + body.substring(0, Math.min(80, body.length()));
            } catch (javax.net.ssl.SSLHandshakeException e) {
                result = "❌ SSL HANDSHAKE FAIL: " + e.getMessage();
            } catch (javax.net.ssl.SSLException e) {
                result = "❌ SSL ERROR: " + e.getMessage();
            } catch (Exception e) {
                result = "❌ ERREUR: " + e.getClass().getSimpleName() + " — " + e.getMessage();
            }
            final String finalResult = result;
            android.util.Log.e("LCRDEMO_SSL", finalResult);
            runOnUiThread(() -> toast(finalResult));
        }).start();
    }

    // ✅ FIX 3 août 2026 : reflète le VRAI service HTTPS permanent
    // (LcrHttpService), pas l'ancienne instance locale apiServer (legacy).
    private void refreshApiStatus() {
        if (txtApiStatus == null) return;
        boolean httpsRunning = LcrHttpService.isApiRunning();
        txtApiStatus.setText("Status: " + (httpsRunning ? "RUNNING (service permanent)" : "STOPPED"));
        if (txtApiUrl != null) {
            txtApiUrl.setText("https://127.0.0.1:" + LcrHttpService.getApiPort());
        }
        // Boutons legacy — désactivés en permanence, le service tourne déjà
        // seul en continu. Conservés visuellement pour l'instant (à retirer).
        if (btnApiStart != null) btnApiStart.setEnabled(false);
        if (btnApiStop != null) btnApiStop.setEnabled(false);
    }

    private void onApiLine(String line) {
        if (line == null) return;

        Integer rid = parseRid(line);
        boolean isReq = line.contains("] REQ ");
        boolean isResp = line.contains("] RESP ");

        if (rid != null && isReq) {
            String path = parseReqPath(line);
            if (path != null) apiRidToPath.put(rid, path);

            Integer node = extractNodeFromPath(path);
            if (node == null && currentRegNode > 0) node = currentRegNode;

            String jobId = extractJobIdFromPath(path);
            if (jobId != null) {
                if (apiJobSeen.contains(jobId)) return;
                apiJobSeen.add(jobId);
                apiFirstJobRid.add(rid);
                logApi(node, line);
                return;
            }

            logApi(node, line);
            return;
        }

        if (rid != null && isResp) {
            String path = apiRidToPath.remove(rid);
            Integer node = extractNodeFromPath(path);
            if (node == null && currentRegNode > 0) node = currentRegNode;

            String jobId = extractJobIdFromPath(path);
            if (jobId != null) {
                if (apiFirstJobRid.remove(rid)) {
                    logApi(node, line);
                    return;
                }
                if (isJobDoneRespLine(line)) logApi(node, line);
                return;
            }

            logApi(node, line);
            return;
        }

        logApi((currentRegNode > 0 ? currentRegNode : null), line);
    }

    // =========================
    // Restauration depuis un fichier .db choisi (sélecteur Android)
    // =========================
    private static final int REQ_PICK_RESTORE_DB = 9110; // (9103 = REQ_ENABLE_BT, 9104 = REQ_STORAGE_LEGACY, 9105 = REQ_LOCATION_BT_SIGNAL)

    private void ouvrirSelecteurRestaurationDb() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_PICK_RESTORE_DB);
        } catch (Exception e) {
            toast("Sélecteur de fichiers indisponible: " + e.getMessage());
        }
    }

    /**
     * Vérifie le fichier choisi AVANT d'écraser quoi que ce soit : copie en cache, ouverture en
     * lecture seule, integrity_check, type de BD reconnu par ses tables (filgo_delivery_status ou
     * delivery_summary), version compatible. Puis demande confirmation et restaure (même
     * mécanisme + redémarrage que les backups Support).
     */
    private void preparerRestaurationDepuisFichier(final Uri uri) {
        new Thread(() -> {
            java.io.File tmp = new java.io.File(getCacheDir(), "restore_check.db");
            String erreur = null;
            boolean estStatus = false, estLcr = false;
            long nbLignes = -1;
            String nomFichier = "fichier choisi";
            try {
                try (android.database.Cursor cn = getContentResolver().query(uri, null, null, null, null)) {
                    if (cn != null && cn.moveToFirst()) {
                        int ix = cn.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                        if (ix >= 0 && cn.getString(ix) != null) nomFichier = cn.getString(ix);
                    }
                } catch (Exception ignored) {}
                try (java.io.InputStream in = getContentResolver().openInputStream(uri);
                     java.io.OutputStream out = new java.io.FileOutputStream(tmp)) {
                    if (in == null) throw new java.io.IOException("lecture impossible");
                    byte[] buf = new byte[64 * 1024];
                    int r;
                    while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                }
                android.database.sqlite.SQLiteDatabase chk = android.database.sqlite.SQLiteDatabase.openDatabase(
                        tmp.getPath(), null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY);
                try {
                    try (android.database.Cursor c = chk.rawQuery("PRAGMA integrity_check", null)) {
                        String res = (c != null && c.moveToFirst()) ? c.getString(0) : "?";
                        if (!"ok".equalsIgnoreCase(res)) erreur = "integrity_check: " + res;
                    }
                    try (android.database.Cursor c = chk.rawQuery(
                            "SELECT name FROM sqlite_master WHERE type='table'", null)) {
                        while (c != null && c.moveToNext()) {
                            String t = c.getString(0);
                            if ("filgo_delivery_status".equals(t)) estStatus = true;
                            if ("delivery_summary".equals(t)) estLcr = true;
                        }
                    }
                    if (erreur == null && estStatus == estLcr) {
                        erreur = "BD non reconnue (ni filgo_delivery_status, ni lcr_delivery)";
                    }
                    if (erreur == null && estStatus) {
                        int ver = 0;
                        try (android.database.Cursor c = chk.rawQuery("PRAGMA user_version", null)) {
                            if (c != null && c.moveToFirst()) ver = c.getInt(0);
                        }
                        if (ver > com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DB_VERSION) {
                            erreur = "version " + ver + " plus récente que l'app ("
                                + com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DB_VERSION + ")";
                        }
                        try (android.database.Cursor c = chk.rawQuery(
                                "SELECT COUNT(*) FROM filgo_delivery_status", null)) {
                            if (c != null && c.moveToFirst()) nbLignes = c.getLong(0);
                        }
                    }
                } finally {
                    try { chk.close(); } catch (Exception ignored) {}
                }
            } catch (Exception e) {
                erreur = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            } finally {
                try { tmp.delete(); } catch (Exception ignored) {}
            }

            final String fErreur = erreur;
            final boolean fStatus = estStatus;
            final long fNb = nbLignes;
            final String fNom = nomFichier;
            runOnUiThread(() -> {
                if (fErreur != null) {
                    Toast.makeText(this, "Fichier refusé (" + fNom + ") : " + fErreur, Toast.LENGTH_LONG).show();
                    return;
                }
                String label = fNom + (fStatus
                    ? " \u2014 filgo_delivery_status.db (" + fNb + " ligne(s)); lcr_delivery.db inchangée"
                    : " \u2014 lcr_delivery.db; filgo_delivery_status.db inchangée");
                com.pa.lcr.lcp.storage.DeliveryLogStore.BackupInfo info =
                    new com.pa.lcr.lcp.storage.DeliveryLogStore.BackupInfo(
                        label, System.currentTimeMillis(), fStatus ? null : uri, fStatus ? uri : null);
                confirmerEtRestaurerBackup(info);
            });
        }, "RestoreDbPick").start();
    }

    private void confirmerEtRestaurerBackup(final com.pa.lcr.lcp.storage.DeliveryLogStore.BackupInfo chosen) {
        new android.app.AlertDialog.Builder(this)
            .setTitle("Confirmer la restauration")
            .setMessage("Ceci va REMPLACER complètement les données Support actuelles "
                + "par le contenu de :\n\n" + chosen.displayLabel
                + "\n\nL'app redémarrera automatiquement juste après. Continuer?")
            .setPositiveButton("Restaurer", (d2, w2) -> {
                // Fermer toute connexion SQLite ouverte avant d'écraser le fichier.
                try { if (deliveryStore != null) deliveryStore.close(); } catch (Exception ignored) {}
                com.pa.lcr.lcp.storage.DeliveryLogStore.restoreFromBackupAsync(
                    getApplicationContext(), chosen, (success, errorMessage) -> runOnUiThread(() -> {
                    if (success) {
                        Toast.makeText(this, "Restauration réussie — redémarrage...", Toast.LENGTH_LONG).show();
                        ui.postDelayed(() -> {
                            try {
                                android.content.Intent intent = getPackageManager()
                                    .getLaunchIntentForPackage(getPackageName());
                                if (intent != null) {
                                    intent.addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                                        | android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                                    startActivity(intent);
                                }
                                android.os.Process.killProcess(android.os.Process.myPid());
                            } catch (Exception e) {
                                android.util.Log.e("MainActivity", "Restart après restauration ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "MainActivity.Restart", e); } catch (Exception ignored) {}
                            }
                        }, 1200);
                    } else {
                        Toast.makeText(this, "Échec de la restauration : " + errorMessage, Toast.LENGTH_LONG).show();
                    }
                }));
            })
            .setNegativeButton("Annuler", null)
            .show();
    }

    // =========================
    // Backup DB
    // =========================
    private static final int REQ_PICK_BACKUP_DIR = 9102;
    private static final String PREF_BACKUP_DIR_URI = "backup_dir_uri";

    private void doBackupDb() {
        if (deliveryStore == null) {
            toast("Backup DB impossible: store absent");
            return;
        }

        Uri savedDir = getSavedBackupDirUri();
        if (savedDir != null) {
            backupDbToChosenDir(savedDir);
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            String name = "lcr_delivery_" + com.pa.lcr.lcp.storage.NomBd.etiquette(MainActivity.this) + "_" + utcStamp() + ".db";
            deliveryStore.backupDbToDownloadsAsync(this, name, (ok, fileName, detail) -> {
                if (ok) toast("Backup OK (Downloads): " + fileName);
                else toast("Backup FAIL: " + fileName + " " + detail);
            });
            String statusName = "filgo_delivery_status_" + com.pa.lcr.lcp.storage.NomBd.etiquette(MainActivity.this) + "_" + utcStamp() + ".db";
            backupRawDbToDownloadsQ(LcrDeliveryStatusDb.DB_NAME, statusName, (ok, fileName, detail) -> {
                if (ok) toast("Backup OK (Downloads): " + fileName);
                else android.util.Log.w("MainActivity", "Backup filgo_delivery_status.db FAIL: " + detail);
            });
        } else {
		// Android 9 et - : tenter Downloads si permission accordée, sinon demander permission puis fallback dossier
		if (ensureLegacyStoragePermissionForDownloads(true)) {
			String name = "lcr_delivery_" + com.pa.lcr.lcp.storage.NomBd.etiquette(MainActivity.this) + "_" + utcStamp() + ".db";
			deliveryStore.backupDbToDownloadsAsync(this, name, (ok, fileName, detail) -> {
				if (ok) toast("Backup OK (Downloads): " + fileName);
				else toast("Backup FAIL: " + fileName + " " + detail);
			});
			String statusName = "filgo_delivery_status_" + com.pa.lcr.lcp.storage.NomBd.etiquette(MainActivity.this) + "_" + utcStamp() + ".db";
			backupRawDbToDownloadsLegacy(LcrDeliveryStatusDb.DB_NAME, statusName, (ok, fileName, detail) -> {
				if (ok) toast("Backup OK (Downloads): " + fileName);
				else android.util.Log.w("MainActivity", "Backup filgo_delivery_status.db FAIL: " + detail);
			});
		} else {
			requestBackupDir();
		}
	}
    }

    private interface RawBackupCallback {
        void onDone(boolean ok, String fileName, String detail);
    }

    /**
     * Copie brute d'un fichier SQLite quelconque vers Downloads via MediaStore (Android Q+).
     * Ajouté pour que filgo_delivery_status.db (LcrDeliveryStatusDb) soit exporté au même
     * titre que la base de DeliveryLogStore — jusqu'ici seule cette dernière l'était.
     */
    private void backupRawDbToDownloadsQ(String dbName, String destName, RawBackupCallback cb) {
        new Thread(() -> {
            try {
                java.io.File src = getDatabasePath(com.pa.lcr.lcp.storage.NomBd.pour(this, dbName));
                if (src == null || !src.exists()) {
                    cb.onDone(false, destName, "DB introuvable (" + dbName + ")");
                    return;
                }
                android.content.ContentValues cv = new android.content.ContentValues();
                cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, destName);
                cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/x-sqlite3");
                cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS);

                Uri outUri = getContentResolver().insert(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (outUri == null) {
                    cb.onDone(false, destName, "insert MediaStore a échoué");
                    return;
                }
                try (java.io.InputStream in = new java.io.FileInputStream(src);
                     java.io.OutputStream out = getContentResolver().openOutputStream(outUri)) {
                    if (out == null) {
                        cb.onDone(false, destName, "output stream null");
                        return;
                    }
                    byte[] buf = new byte[64 * 1024];
                    int r;
                    while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                    out.flush();
                }
                cb.onDone(true, destName, null);
            } catch (Exception e) {
                cb.onDone(false, destName, e.getMessage());
            }
        }).start();
    }

    /**
     * Copie brute vers Downloads pour Android 9-10 (permission legacy déjà accordée
     * par ensureLegacyStoragePermissionForDownloads avant cet appel).
     */
    private void backupRawDbToDownloadsLegacy(String dbName, String destName, RawBackupCallback cb) {
        new Thread(() -> {
            try {
                java.io.File src = getDatabasePath(com.pa.lcr.lcp.storage.NomBd.pour(this, dbName));
                if (src == null || !src.exists()) {
                    cb.onDone(false, destName, "DB introuvable (" + dbName + ")");
                    return;
                }
                java.io.File downloads = android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS);
                java.io.File dest = new java.io.File(downloads, destName);
                try (java.io.InputStream in = new java.io.FileInputStream(src);
                     java.io.OutputStream out = new java.io.FileOutputStream(dest)) {
                    byte[] buf = new byte[64 * 1024];
                    int r;
                    while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                    out.flush();
                }
                cb.onDone(true, destName, null);
            } catch (Exception e) {
                cb.onDone(false, destName, e.getMessage());
            }
        }).start();
    }

    private void requestBackupDir() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        i.addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        i.addFlags(Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        startActivityForResult(i, REQ_PICK_BACKUP_DIR);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == REQ_ENABLE_BT) {
            refreshBondedBtList();
            return;
        }

        if (requestCode == REQ_PICK_RESTORE_DB) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                toast("Restauration: sélection annulée");
                return;
            }
            preparerRestaurationDepuisFichier(data.getData());
            return;
        }

        if (requestCode == REQ_PICK_BACKUP_DIR) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                toast("Backup: sélection de dossier annulée");
                return;
            }
            Uri dirUri = data.getData();
            final int takeFlags = data.getFlags() & (
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            );
                        try { getContentResolver().takePersistableUriPermission(dirUri, takeFlags); } catch (Exception ignored) {}
            saveBackupDirUri(dirUri);
            toast("Backup: dossier enregistré");
            backupDbToChosenDir(dirUri);
        }
    }

    private Uri getSavedBackupDirUri() {
        SharedPreferences prefs = getSharedPreferences("prefs", MODE_PRIVATE);
        String s = prefs.getString(PREF_BACKUP_DIR_URI, null);
        if (s == null || s.trim().isEmpty()) return null;
        try { return Uri.parse(s); } catch (Exception e) { return null; }
    }

    private void saveBackupDirUri(Uri uri) {
        SharedPreferences prefs = getSharedPreferences("prefs", MODE_PRIVATE);
        prefs.edit().putString(PREF_BACKUP_DIR_URI, uri.toString()).apply();
    }

    private void backupDbToChosenDir(Uri dirUri) {
        try {
            java.io.File dbFile = getDatabasePath(com.pa.lcr.lcp.storage.NomBd.pour(this, DeliveryDb.DB_NAME));
            if (dbFile == null || !dbFile.exists()) {
                toast("Backup FAIL: DB introuvable (" + DeliveryDb.DB_NAME + ")");
                return;
            }

            if (deliveryStore != null) deliveryStore.checkpointWalBestEffort();

            String name = "lcr_delivery_" + com.pa.lcr.lcp.storage.NomBd.etiquette(MainActivity.this) + "_" + utcStamp() + ".db";
            DocumentFile dir = DocumentFile.fromTreeUri(this, dirUri);
            if (dir == null || !dir.canWrite()) {
                toast("Backup FAIL: dossier non accessible en écriture");
                return;
            }

            DocumentFile existing = dir.findFile(name);
            if (existing != null) { try { existing.delete(); } catch (Exception ignore) {} }

            DocumentFile target = dir.createFile("application/x-sqlite3", name);
            if (target == null || target.getUri() == null) {
                toast("Backup FAIL: création du fichier impossible");
                return;
            }

            Uri outUri = target.getUri();
            try (java.io.InputStream in = new java.io.FileInputStream(dbFile);
                 java.io.OutputStream out = getContentResolver().openOutputStream(outUri)) {

                if (out == null) {
                    toast("Backup FAIL: output stream null");
                    return;
                }

                byte[] buf = new byte[64 * 1024];
                int r;
                while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                out.flush();
            }

            // ✅ Étendre le backup pour ramasser aussi filgo_delivery_status.db
            // (LcrDeliveryStatusDb) — jusqu'ici seul DeliveryDb était exporté ici,
            // donc les tables de LcrDeliveryStatusDb (totaux NET/GROSS par WO)
            // n'apparaissaient jamais dans le backup.
            String statusName = "filgo_delivery_status_" + com.pa.lcr.lcp.storage.NomBd.etiquette(MainActivity.this) + "_" + utcStamp() + ".db";
            boolean statusOk = copyRawDbToDir(dir, LcrDeliveryStatusDb.DB_NAME, statusName);

            toast("Backup OK (dossier choisi): " + name
                + (statusOk ? " + " + statusName : " (filgo_delivery_status.db absent)"));

        } catch (Exception e) {
            toast("Backup FAIL: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
        }
    }

    /**
     * Copie brute d'un fichier SQLite quelconque vers un dossier SAF déjà ouvert.
     * Utilisé pour ajouter filgo_delivery_status.db au backup existant sans dupliquer
     * toute la logique de copie déjà en place pour DeliveryDb.
     */
    private boolean copyRawDbToDir(DocumentFile dir, String dbName, String destName) {
        try {
            java.io.File src = getDatabasePath(com.pa.lcr.lcp.storage.NomBd.pour(this, dbName));
            if (src == null || !src.exists()) return false;

            DocumentFile existing = dir.findFile(destName);
            if (existing != null) { try { existing.delete(); } catch (Exception ignore) {} }

            DocumentFile target = dir.createFile("application/x-sqlite3", destName);
            if (target == null || target.getUri() == null) return false;

            try (java.io.InputStream in = new java.io.FileInputStream(src);
                 java.io.OutputStream out = getContentResolver().openOutputStream(target.getUri())) {
                if (out == null) return false;
                byte[] buf = new byte[64 * 1024];
                int r;
                while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                out.flush();
            }
            return true;
        } catch (Exception e) {
            android.util.Log.w("MainActivity", "copyRawDbToDir(" + dbName + ") ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "MainActivity.copyRawDbToDir", e); } catch (Exception ignored) {}
            return false;
        }
    }

    private static String utcStamp() {
        SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd'T'HH-mm-ss'Z'", Locale.ROOT);
        df.setTimeZone(TimeZone.getTimeZone("UTC"));
        return df.format(new Date());
    }

    // =========================
    // Log principal via LogBus
    // =========================
    private void scheduleMainLogRefresh() {
        if (txtLog == null) return;
        if (cbShowLog != null && !cbShowLog.isChecked()) return;

        long now = System.currentTimeMillis();
        long dt = now - lastMainLogRefreshMs;

        if (dt >= MAIN_LOG_REFRESH_MIN_MS && !mainLogRefreshPending) {
            lastMainLogRefreshMs = now;
            refreshGlobalLogView();
            return;
        }

        if (mainLogRefreshPending) return;
        mainLogRefreshPending = true;

        long delay = Math.max(0L, MAIN_LOG_REFRESH_MIN_MS - dt);
        ui.postDelayed(() -> {
            mainLogRefreshPending = false;
            lastMainLogRefreshMs = System.currentTimeMillis();
            refreshGlobalLogView();
        }, delay);
    }

    private void refreshGlobalLogView() {
        if (txtLog == null) return;
        if (cbShowLog != null && !cbShowLog.isChecked()) return;

        List<LogBus.LogEvent> events = LogBus.snapshotGlobal(1400, mainLogViewSinceMs);
        txtLog.setText(LogBus.buildText(events));
    }

    private void logUi(Integer node, String msg) {
        if (msg == null) return;
        int n = (node != null ? node : 0);
        LogBus.ui(n, maybeUiTimestamp(msg));
    }

    private void logApi(Integer node, String msg) {
        if (msg == null) return;
        int n = (node != null ? node : 0);
        LogBus.api(n, msg);
    }

    private void logErr(Integer node, String msg) {
        if (msg == null) return;
        int n = (node != null ? node : 0);
        LogBus.api(n, "[ERR] " + msg);
    }

    private String maybeUiTimestamp(String line) {
        if (!logTsEnabled) return line;
        return uiTs() + " " + line;
    }

    private String uiTs() {
        SimpleDateFormat df = new SimpleDateFormat("HH:mm:ss.SSS", Locale.CANADA_FRENCH);
        return df.format(new Date(System.currentTimeMillis()));
    }

    private int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    public void toast(String s) {
        ui.post(() -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show());
    }

    private static String safeMsg(Exception e) {
        if (e == null) return "";
        String m = e.getMessage();
        return (m == null) ? e.getClass().getSimpleName() : m;
    }

    // =========================
    // CONFIGURE: Status UI (media + nodes)
    // =========================
    private void updateMediaStatusUi() {
        try {
            String s;
            boolean usbReady = (UsbSession.getPort() != null);
            boolean btReady = (btSocket != null && btSocket.isConnected());
            if (usbReady) s = "Média : USB (prêt)";
            else if (btReady) s = "Média : BT (connecté)";
            else s = "Média : —";
            if (txtMediaActive != null) txtMediaActive.setText(s);
        } catch (Exception ignored) {}
    }

    private void updateNodesStatusUi() {
        try {
            if (txtNodesActive == null) return;
            if (nodeItems == null || nodeItems.isEmpty()) {
                txtNodesActive.setText("Nodes : —");
                return;
            }
            int count = nodeItems.size();
            StringBuilder sb = new StringBuilder();
            sb.append("Nodes : ").append(count).append(" (");
            int shown = 0;
            for (NodeScanItem it : nodeItems) {
                if (it == null) continue;
                if (shown > 0) sb.append(", ");
                sb.append(it.lcrnode);
                shown++;
                if (shown >= 3) break;
            }
            if (count > 3) sb.append(", …");
            sb.append(")");
            txtNodesActive.setText(sb.toString());
        } catch (Exception ignored) {}
    }

    // =========================
    // CONFIGURE: Bluetooth (paired only)
    // =========================
    
 // =========================
 // ✅ Storage legacy (Android 9 / API 28) : permission runtime
 // - Requis pour écrire dans /storage/emulated/0/Download
 // - Sur Android 10+ : non requis (MediaStore / scoped storage)
 // =========================
 private boolean ensureLegacyStoragePermissionForDownloads(boolean prompt) {
     try {
         // Android 10+ : pas besoin
         if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return true;
         // Android 9 et - : WRITE_EXTERNAL_STORAGE runtime (API 23+)
         if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
         int p = ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE);
         if (p == PackageManager.PERMISSION_GRANTED) return true;
         if (!prompt) return false;
         ActivityCompat.requestPermissions(this,
                 new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE},
                 REQ_STORAGE_LEGACY);
         return false;
     } catch (Exception ignored) {
         return false;
     }
 }

    // =========================
    // ✅ TAB label Net/Gross
    // =========================
    private static String formatQtyLabel(double net, double gross) {
        return String.format(java.util.Locale.ROOT, " | N=%.2f G=%.2f", net, gross);
    }


private boolean ensureBtConnectPermission() {
        // Android 9: pas de permission runtime; Android 12+: BLUETOOTH_CONNECT.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true;

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED) {
            return true;
        }

        ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.BLUETOOTH_CONNECT}, 9101);
        return false;
    }

    private void refreshBondedBtList() {
        if (!ensureBtConnectPermission()) {
            if (txtBtStatus != null) txtBtStatus.setText("BT : permission requise (BLUETOOTH_CONNECT)");
            logMedia1("BT Refresh: permission");
            return;
        }

        btBonded.clear();

        if (btAdapter == null) {
            if (txtBtStatus != null) txtBtStatus.setText("BT : non disponible");
            logMedia1("BT Refresh: non dispo");
            return;
        }

        try {
            if (!btAdapter.isEnabled()) {
                if (txtBtStatus != null) txtBtStatus.setText("BT : désactivé — activation requise");
                try {
                    Intent i = new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE);
                    startActivityForResult(i, REQ_ENABLE_BT);
                } catch (Exception ignored) {}
                logMedia1("BT Refresh: BT OFF");
                return;
            }
        } catch (Exception ignored) {}

        try {
            Set<BluetoothDevice> bonded = btAdapter.getBondedDevices();
            if (bonded != null) btBonded.addAll(bonded);
        } catch (Exception e) {
            if (txtBtStatus != null) txtBtStatus.setText("BT : erreur liste appairés");
            logMedia1("BT Refresh: ÉCHEC");
            return;
        }

        List<String> labels = new ArrayList<>();
        for (BluetoothDevice d : btBonded) {
            String name = (d.getName() != null) ? d.getName() : "(no-name)";
            String mac = (d.getAddress() != null) ? d.getAddress() : "";
            labels.add(name + " — " + mac);
        }

        if (btAdapterUi == null) {
            btAdapterUi = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, labels);
            btAdapterUi.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            if (spnBtBonded != null) spnBtBonded.setAdapter(btAdapterUi);
        } else {
            btAdapterUi.clear();
            btAdapterUi.addAll(labels);
            btAdapterUi.notifyDataSetChanged();
        }

        if (txtBtStatus != null) txtBtStatus.setText("BT : " + labels.size() + " appareil(s) appairé(s)");
        logMedia1("BT Refresh: appairés=" + btBonded.size());
    }

    /**
     * Vrai si cet appareil Bluetooth appairé est une IMPRIMANTE (30 oct 2026, demande Paul : le diagnostic / la
     * validation ne doit provoquer aucune réaction des imprimantes Brother PJ et RJ, on veut seulement savoir si
     * elles sont actives). La recherche d'un registre perdu saute les imprimantes ; la validation les teste par
     * simple connexion, sans aucune commande (le balayage des nodes LCP n'est jamais envoyé à une imprimante). Reconnue par : sa MAC dans les imprimantes ajoutées dans Filgo-Registre
     * (imprimante_citerne), sa classe Bluetooth « Imaging », ou un nom de modèle d'imprimante (PJ-, RJ-, QL-, TD-, TM-).
     * Au moindre doute d'accès (permission, erreur), l'appareil n'est PAS exclu : le comportement d'avant est conservé.
     */
    private boolean estImprimanteBt(BluetoothDevice d) {
        // 16 déc. 2026 : logique déplacée dans BtFiltre (partagée avec la recherche automatique de MultiRegisterApiFacadeImpl).
        return com.pa.lcr.lcp.transport.BtFiltre.estImprimante(this, d);
    }

    private BluetoothDevice getSelectedBonded() {
        if (spnBtBonded == null) return null;
        int idx = spnBtBonded.getSelectedItemPosition();
        if (idx < 0 || idx >= btBonded.size()) return null;
        return btBonded.get(idx);
    }

    /** ✅ AJOUTÉ (10 août 2026, demande Paul — "je veux que tu me donnes les
     *  candidats (les médias) à valider, je veux être capable d'annuler si
     *  je vois que le candidat n'est pas présent, cela sans briser l'apk") —
     *  liste RÉELLEMENT tous les candidats possibles (USB si présent, CHAQUE
     *  appareil BT appairé, CHAQUE appareil TCP déjà connu) — pas juste "le
     *  média actif" — et les teste un par un, en affichant le résultat de
     *  chacun IMMÉDIATEMENT (pas en bloc à la fin). Annulable à tout moment
     *  ENTRE deux candidats. STRICTEMENT EN LECTURE SEULE : ouvre son propre
     *  transport temporaire pour chaque test, ne touche JAMAIS
     *  RegisterSessionManager/DeliveryController, ne persiste rien, ne
     *  change aucun réglage — impossible que ça casse quoi que ce soit,
     *  contrairement à l'incident précédent (qui changeait un réglage
     *  persistant). Ferme proprement tout ce qu'elle ouvre elle-même. */
    private static final int[] BAUD_VALUES = {57600, 19200, 9600, 4800, 2400};

    // ⚠️ IMPORTANT (20 août 2026, demande Paul — "on a trois possibilités
    // le usb, le bt, le tcp Nport... ils doivent tous eux aussi être
    // programmé pour communiquer en 19200") — TOUT ce qui suit (Forcer la
    // vitesse, Détecter la vitesse, l'intégration dans "Démarrer la
    // validation") est VOLONTAIREMENT scopé à USB seulement. Pour BT et
    // TCP N-Port, il y a un appareil intermédiaire (le pont Bluetooth-
    // série, ou le boîtier N-Port) qui a SA PROPRE configuration de débit,
    // séparée du registre — changer le débit du LCR-II sans reconfigurer
    // aussi ce pont/N-Port casse la communication même si le registre et
    // l'app seraient d'accord entre eux. Reconfigurer ces appareils
    // intermédiaires n'est PAS fait ici — méthode propre à chaque
    // fabricant (souvent web/Telnet), hors du protocole LCP. Voir
    // guide_support_terrain.md, section "PLAN D'ACTION DÉPLOIEMENT" pour
    // la checklist complète de synchronisation des trois points.
    //
    // ✅ AJOUTÉ (20 août 2026, demande Paul — "moyen de savoir quel est la
    // vitesse du registre au départ") — USB seulement, confirmé par Paul.
    // Essaie chaque débit candidat, dans l'ordre du plus probable au moins
    // probable (19200 confirmé fonctionnel sur cette flotte, en premier),
    // via une sonde légère (GET_FIELD #80, le #série) sur un LcpLink
    // TEMPORAIRE lié au port déjà ouvert — jamais de session enregistrée
    // dans RegisterSessionManager pendant la détection, pour ne rien
    // perturber d'actif. Hypothèse posée : node=250 (adresse d'usine par
    // défaut Liquid Controls, confirmée dans le PDF) — pas garanti sur
    // toute la flotte, mais la meilleure supposition de départ.
    private static final int[] BAUD_DETECT_ORDER = {19200, 9600, 57600, 4800, 2400};

    // ✅ AJOUTÉ (20 août 2026, demande Paul — "ajouter dans la validation la
    // détection du baud rate") — factorisé depuis detecterVitesseUsb() pour
    // être réutilisable ici ET par le bouton dédié. Retourne le débit
    // trouvé, ou -1 si aucun candidat ne répond. Remet le port au débit
    // trouvé avant de retourner (laisse la connexion utilisable ensuite).
    // ✅ AJOUTÉ (9 sept 2026, demande Paul — "on va voir sur quel baud
    // c'est testé et qu'est-ce qu'on a en retour") — teste TOUS les
    // débits candidats (pas juste jusqu'au premier succès comme
    // detecterBaudSurPort() ci-dessous, gardée pour compatibilité),
    // rapporte le vrai résultat pour chacun — visibilité complète, pas
    // juste la réponse finale. Remet le port au débit qui a vraiment
    // répondu à la fin (ou 19200 par défaut si aucun n'a répondu).
    private java.util.List<String> detecterBaudDetaille(UsbSerialPort port, int node) {
        java.util.List<String> lignes = new java.util.ArrayList<>();
        int baudTrouve = -1;
        for (int candidat : BAUD_DETECT_ORDER) {
            long t0 = System.currentTimeMillis();
            try {
                port.setParameters(candidat, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
                Thread.sleep(150);
                com.pa.lcr.lcp.transport.UsbTransportIo io =
                        new com.pa.lcr.lcp.transport.UsbTransportIo(
                                com.pa.lcr.lcp.transport.MediaTransportManager.KEY_USB + ":DETECT",
                                port, "Détection débit détaillée (temporaire)", 0);
                com.pa.lcr.lcp.LcpLink probe = new com.pa.lcr.lcp.LcpLink(io, node, 255, true);
                byte[] serial = probe.opGetField(80, 1500);
                long ms = System.currentTimeMillis() - t0;
                if (serial != null && serial.length > 0) {
                    String serialStr = decodeSerialBytes(serial);
                    lignes.add("  " + candidat + " bauds : ✅ répond — #série=" + (serialStr != null ? serialStr : "?") + " (" + ms + "ms)");
                    if (baudTrouve < 0) baudTrouve = candidat;
                } else {
                    lignes.add("  " + candidat + " bauds : ⚠ aucune donnée reçue (" + ms + "ms)");
                }
            } catch (Exception e) {
                long ms = System.currentTimeMillis() - t0;
                lignes.add("  " + candidat + " bauds : ❌ " + e.getClass().getSimpleName() + " (" + ms + "ms)");
            }
        }
        try {
            port.setParameters(baudTrouve > 0 ? baudTrouve : 19200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
        } catch (Exception ignored) {}
        return lignes;
    }

    private int detecterBaudSurPort(UsbSerialPort port, int node) {
        for (int candidat : BAUD_DETECT_ORDER) {
            try {
                port.setParameters(candidat, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
                Thread.sleep(150);
                com.pa.lcr.lcp.transport.UsbTransportIo io =
                        new com.pa.lcr.lcp.transport.UsbTransportIo(
                                com.pa.lcr.lcp.transport.MediaTransportManager.KEY_USB + ":DETECT",
                                port, "Détection débit (temporaire)", 0);
                com.pa.lcr.lcp.LcpLink probe = new com.pa.lcr.lcp.LcpLink(io, node, 255, true);
                byte[] serial = probe.opGetField(80, 1500);
                if (serial != null && serial.length > 0) return candidat;
            } catch (Exception ignored) {}
        }
        return -1;
    }

    // ✅ RETIRÉ (20 août 2026, demande Paul — "la section détecter la
    // vitesse n'est plus utile") — detecterVitesseUsb() (bouton séparé)
    // supprimée. detecterBaudSurPort() ci-dessus reste utilisée, appelée
    // directement depuis validerUnCandidatLectureSeule().

    // ✅ AJOUTÉ (20 août 2026, demande Paul — "gérer le baud rate dans le
    // registre à partir de l'apk") — envoie Set Baud (0x7C) au registre
    // via le controller actif du tab USB, PUIS reconfigure IMMÉDIATEMENT
    // le port USB déjà ouvert (usbPort.setParameters — pas de fermeture/
    // réouverture, juste un changement de paramètres sur la même
    // connexion) au même nouveau débit. Vérifie ensuite que la
    // communication fonctionne réellement (une vraie lecture GET_FIELD) —
    // si ça échoue, retente automatiquement l'ancien débit pour récupérer,
    // au lieu de laisser l'app déconnectée sans recours.
    private void forcerVitesseRegistre(int baudIdx, TextView resultView, Button btn) {
        if (baudIdx < 0 || baudIdx >= BAUD_VALUES.length) return;
        int nouveauBaud = BAUD_VALUES[baudIdx];
        UsbSerialPort port = UsbSession.getPort();
        if (port == null || usbPort == null) {
            if (resultView != null) resultView.setText("❌ Aucun port USB ouvert — connecte d'abord via USB");
            return;
        }
        // ✅ CORRIGÉ (20 août 2026) — node retrouvé dynamiquement depuis le
        // tab USB actif, au lieu d'un 250 codé en dur (valide seulement
        // pour le banc de test — sur la vraie flotte, chaque camion a
        // potentiellement un node différent selon sa config LCR).
        int nodeUsb = -1;
        synchronized (tabsByKey) {
            for (TabSpec s : tabsByKey.values()) {
                if (s != null && com.pa.lcr.lcp.transport.MediaTransportManager.KEY_USB.equals(s.transportKey)) {
                    nodeUsb = s.node;
                    break;
                }
            }
        }
        if (nodeUsb < 0) {
            if (resultView != null) resultView.setText("❌ Aucun tab USB actif trouvé — node introuvable");
            return;
        }
        final int nodeFinal = nodeUsb;
        com.pa.lcr.lcp.DeliveryController dc =
                com.pa.lcr.lcp.RegisterSessionManager.get(this)
                        .getController(com.pa.lcr.lcp.transport.MediaTransportManager.KEY_USB, nodeFinal);
        if (dc == null) {
            if (resultView != null) resultView.setText("❌ Aucune session registre USB active");
            return;
        }
        btn.setEnabled(false);
        if (resultView != null) resultView.setText("⏳ Envoi Set Baud (" + nouveauBaud + ")...");
        int ancienBaud = 19200; // débit courant confirmé sur ce parc — voir commentaire d'origine ligne ~4924
        scanExec.execute(() -> {
            String log;
            try {
                dc.setBaud(baudIdx);
                LogBus.ui(nodeFinal, "[BAUD] Set Baud envoyé — index=" + baudIdx + " (" + nouveauBaud + ")");
                Thread.sleep(300); // laisse le registre appliquer avant de changer notre propre port

                port.setParameters(nouveauBaud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
                LogBus.ui(nodeFinal, "[BAUD] Port USB reconfiguré localement à " + nouveauBaud);

                boolean ok = false;
                try {
                    dc.requestStatus();
                    ok = true;
                } catch (Exception ignored) {}

                if (ok) {
                    log = "✅ Débit changé avec succès — registre et app à " + nouveauBaud + " bauds";
                    LogBus.ui(nodeFinal, "[BAUD] " + log);
                } else {
                    // ✅ Filet de sécurité — retour automatique à l'ancien débit
                    LogBus.err(nodeFinal, "MainActivity.forcerVitesseRegistre",
                            new Exception("Communication perdue après changement à " + nouveauBaud + " — retour à " + ancienBaud));
                    try {
                        port.setParameters(ancienBaud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
                        Thread.sleep(300);
                        dc.requestStatus();
                        log = "⚠️ Échec au nouveau débit — récupéré automatiquement à " + ancienBaud + " bauds (registre probablement resté à l'ancien débit aussi)";
                    } catch (Exception e2) {
                        log = "❌ ÉCHEC CRITIQUE — communication perdue, même après retour à " + ancienBaud
                                + ". Reconnexion manuelle requise (débrancher/rebrancher USB).";
                    }
                    LogBus.err(nodeFinal, "MainActivity.forcerVitesseRegistre", new Exception(log));
                }
            } catch (Exception e) {
                log = "❌ Erreur: " + e.getMessage();
                LogBus.err(nodeFinal, "MainActivity.forcerVitesseRegistre", e);
            }
            final String finalLog = log;
            runOnUiThread(() -> {
                if (resultView != null) resultView.setText(finalLog);
                btn.setEnabled(true);
            });
        });
    }

    // ✅ AJOUTÉ (9 sept 2026, demande Paul — nouvel écran de validation,
    // remplace la section "Démarrer la validation" du scroll Configure) —
    // référence statique faible, posée dans onCreate()/effacée dans
    // onDestroy() — permet à RegisterValidationActivity (une Activity
    // séparée) d'appeler dans MainActivity sans dupliquer sa logique déjà
    // prouvée (fermeture des connexions, suppression des tabs, garde
    // livraison active, test par candidat).
    public static MainActivity ACTIVE_INSTANCE;

    /** Callback de progression pour runValidationOnCandidats() — un appel par candidat, plus onDone() à la fin. */
    public interface ValidationProgressListener {
        void onPreparationStep(String message);
        void onCandidatStart(String label, String candidatKey);
        void onCandidatResult(String label, String candidatKey, String resultat);
        void onDone(boolean annule, String messageFinal);
    }

    /**
     * 3 nov 2026 (demande Paul) : clés des candidats (USB, BT:MAC, TCP:ip:port, en MAJUSCULES) dont le média porte
     * une livraison en cours. Ces candidats ne peuvent pas être validés ; les autres le peuvent.
     */
    public java.util.Set<String> candidatsAvecLivraisonActive() {
        return com.pa.lcr.lcp.RegisterSessionManager.get(this).sessionsAvecLivraisonActive().get(0);
    }

    /** Refus si un candidat COCHÉ est le média d'une livraison en cours, sinon null. Les candidats décochés sont ignorés. */
    public String verifierSelectionSansLivraison(java.util.List<String[]> selection) {
        java.util.Set<String> actifs = candidatsAvecLivraisonActive();
        if (actifs.isEmpty() || selection == null) return null;
        StringBuilder sb = new StringBuilder();
        for (String[] c : selection) {
            if (c != null && c.length > 1 && c[1] != null
                    && actifs.contains(c[1].trim().toUpperCase(java.util.Locale.ROOT))) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(c[0]);
            }
        }
        if (sb.length() == 0) return null;
        return "⛔ Validation refusée — une livraison est en cours sur : " + sb
            + ". Décochez ce média pour valider les autres sans y toucher, ou terminez la livraison.";
    }

    /** Progression d'un changement de node (appelée sur le thread UI). */
    public interface NodeChangeListener {
        void onStep(String message);
        void onDone(boolean ok, String message);
    }

    /** Champ LCP 102 = node du registre (Excel de Paul), 2 octets big-endian. */
    static final int FIELD_LCR_NODE = 102;

    /**
     * 3 nov 2026 (demande Paul) — change le node d'un registre LCR-II (champ 102). Étapes : contrôles (plage, livraison,
     * conflit sur le même transport, #série et valeur actuelle relus), écriture, VÉRIFICATION par relecture du #série et
     * du champ à la NOUVELLE adresse, puis fermeture de l'ancienne session, mise à jour de la table registre (la fiche
     * repasse en attente de synchronisation Dataverse), suppression de l'ancien onglet et reconnexion.
     * Chaque étape est écrite dans Support (LogBus, préfixe [NODE]).
     */
    public void changerNodeRegistre(final String transportKey, final int ancienNode, final String serial,
                                    final int nouveauNode, final NodeChangeListener l) {
        new Thread(() -> {
            final java.util.function.Consumer<String> step = m -> {
                try { com.pa.lcr.lcp.log.LogBus.api(ancienNode, "[NODE] " + m); } catch (Exception ignored) {}
                android.util.Log.i("MainActivity", "[NODE] " + m);
                if (l != null) runOnUiThread(() -> l.onStep(m));
            };
            final java.util.function.BiConsumer<Boolean, String> fin = (ok, m) -> {
                try { com.pa.lcr.lcp.log.LogBus.api(ok ? nouveauNode : ancienNode, "[NODE] " + (ok ? "TERMINÉ — " : "ÉCHEC — ") + m); } catch (Exception ignored) {}
                if (l != null) runOnUiThread(() -> l.onDone(ok, m));
            };
            try {
                step.accept("Demande : registre #série=" + serial + ", node " + ancienNode + " → " + nouveauNode
                    + " (transport " + transportKey + ")");
                if (nouveauNode < 1 || nouveauNode > 250) { fin.accept(false, "node hors plage (1 à 250)"); return; }
                if (nouveauNode == ancienNode) { fin.accept(false, "le nouveau node est identique à l'actuel"); return; }
                String refus = verifierAucuneLivraisonActive();
                if (refus != null) { fin.accept(false, refus); return; }
                // Conflit : un autre onglet du MÊME transport ayant déjà ce node.
                synchronized (tabsByKey) {
                    for (TabSpec t : tabsByKey.values()) {
                        if (t != null && t.transportKey != null && t.transportKey.equalsIgnoreCase(transportKey)
                                && t.node == nouveauNode && (t.serialId == null || !t.serialId.trim().equals(serial))) {
                            fin.accept(false, "le node " + nouveauNode + " est déjà utilisé par un autre registre sur ce transport (#série "
                                + t.serialId + ")");
                            return;
                        }
                    }
                }
                com.pa.lcr.lcp.transport.TransportIo io = (mediaTransportManager != null)
                    ? mediaTransportManager.getByKey(transportKey) : null;
                if (io == null || !io.isOpen()) { fin.accept(false, "transport non ouvert (" + transportKey + ")"); return; }

                // Contrôles + écriture, sous le verrou LCP de l'ancien node (même verrou que le contrôleur du registre).
                java.util.concurrent.locks.ReentrantLock lock = com.pa.lcr.lcp.LcpNodeLocks.tryAcquire(
                    ancienNode, com.pa.lcr.lcp.LcpNodeLocks.LOCK_TIMEOUT_MS);
                if (lock == null) { fin.accept(false, "verrou LCP indisponible (registre occupé)"); return; }
                try {
                    com.pa.lcr.lcp.LcpLink lk = new com.pa.lcr.lcp.LcpLink(io, ancienNode, 255, true);
                    byte[] r80 = lk.opGetField(80, 3000);
                    String lu = new String(r80, java.nio.charset.StandardCharsets.UTF_8).split("\u0000")[0].trim();
                    if (!lu.equals(serial)) { fin.accept(false, "#série lu (" + lu + ") différent de celui attendu (" + serial + ") — rien n'a été écrit"); return; }
                    int courant = com.pa.lcr.lcp.LcpLink.bigEndianInt(lk.opGetField(FIELD_LCR_NODE, 3000));
                    step.accept("Lecture avant écriture : #série=" + lu + ", champ " + FIELD_LCR_NODE + " = " + courant);
                    if (courant != ancienNode) { fin.accept(false, "le champ " + FIELD_LCR_NODE + " vaut " + courant + ", pas " + ancienNode + " — rien n'a été écrit"); return; }
                    step.accept("Écriture du champ " + FIELD_LCR_NODE + " = " + nouveauNode);
                    try {
                        lk.opSetField(FIELD_LCR_NODE, new byte[]{ (byte) ((nouveauNode >> 8) & 0xFF), (byte) (nouveauNode & 0xFF) });
                    } catch (java.io.IOException e) {
                        String m = String.valueOf(e.getMessage());
                        if (m.contains("rc=0x23")) {
                            fin.accept(false, "le registre refuse (rc=0x23, champ protégé). Au script, l'écriture passait en RUN : vérifie le niveau de sécurité du registre. Rien n'a été modifié.");
                        } else {
                            fin.accept(false, "écriture refusée : " + m);
                        }
                        return;
                    }
                } finally {
                    com.pa.lcr.lcp.LcpNodeLocks.release(lock);
                }

                // Vérification à la NOUVELLE adresse.
                try { Thread.sleep(700); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                String verifSerial = "?"; int verifNode = -1;
                try {
                    com.pa.lcr.lcp.LcpLink lk2 = new com.pa.lcr.lcp.LcpLink(io, nouveauNode, 255, true);
                    byte[] a = lk2.opGetField(80, 3000);
                    verifSerial = new String(a, java.nio.charset.StandardCharsets.UTF_8).split("\u0000")[0].trim();
                    verifNode = com.pa.lcr.lcp.LcpLink.bigEndianInt(lk2.opGetField(FIELD_LCR_NODE, 3000));
                } catch (Exception e) {
                    step.accept("Relecture à la nouvelle adresse impossible : " + e.getMessage());
                }
                if (!serial.equals(verifSerial) || verifNode != nouveauNode) {
                    fin.accept(false, "écriture envoyée mais NON confirmée à l'adresse " + nouveauNode + " (#série relu=" + verifSerial
                        + ", champ relu=" + verifNode + "). Le registre est peut-être encore à " + ancienNode
                        + " ou à " + nouveauNode + " : vérifie avant toute autre action. Aucune donnée locale n'a été modifiée.");
                    return;
                }
                step.accept("Confirmé à la nouvelle adresse : #série=" + verifSerial + ", champ " + FIELD_LCR_NODE + " = " + verifNode);

                // Après succès : session, base locale, onglet, reconnexion.
                com.pa.lcr.lcp.RegisterSessionManager.get(this).closeSession(transportKey, ancienNode);
                try {
                    new com.pa.lcr.lcp.storage.RegistreStore(getApplicationContext())
                        .upsertDepuisValidation(serial, nouveauNode, null, null, null, null, null, null);
                    step.accept("Base locale : nud=" + nouveauNode + " (fiche en attente de synchronisation Dataverse)");
                } catch (Exception e) {
                    step.accept("Base locale : mise à jour impossible (" + e.getMessage() + ") — à corriger à la prochaine validation");
                }
                java.util.List<String> anciens = new java.util.ArrayList<>();
                synchronized (tabsByKey) {
                    for (java.util.Map.Entry<String, TabSpec> e : tabsByKey.entrySet()) {
                        TabSpec t = e.getValue();
                        if (t != null && t.node == ancienNode && t.serialId != null && t.serialId.trim().equals(serial)) anciens.add(e.getKey());
                    }
                }
                final java.util.concurrent.CountDownLatch uiDone = new java.util.concurrent.CountDownLatch(1);
                runOnUiThread(() -> {
                    try { for (String tk : anciens) { removeTabAndFragment(tk, "NODE_CHANGE"); } }
                    finally { uiDone.countDown(); }
                });
                try { uiDone.await(5, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                step.accept("Ancien onglet supprimé (" + anciens.size() + "), reconnexion à la nouvelle adresse…");
                try {
                    com.pa.lcr.lcp.MultiRegisterApiFacadeImpl facade =
                        new com.pa.lcr.lcp.MultiRegisterApiFacadeImpl(getApplicationContext());
                    com.pa.lcr.lcp.ApiResult r = facade.api_registerConnectAuto(serial, nouveauNode);
                    step.accept("Reconnexion : " + (r != null ? r.msg : "null"));
                } catch (Exception e) {
                    step.accept("Reconnexion automatique impossible (" + e.getMessage() + ") — relance une validation ou un scan.");
                }
                fin.accept(true, "node " + ancienNode + " → " + nouveauNode + ", #série " + serial);
            } catch (Exception e) {
                try { com.pa.lcr.lcp.log.LogBus.err(ancienNode, "MainActivity.changerNodeRegistre", e); } catch (Exception ignored) {}
                fin.accept(false, "erreur : " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }).start();
    }

    /** Retourne le refus si une livraison est active quelque part, sinon null. Vérification seule, sans effet de bord. */
    public String verifierAucuneLivraisonActive() {
        if (com.pa.lcr.lcp.RegisterSessionManager.get(this).isAnyDeliveryActiveAnywhere()) {
            return "⛔ Validation impossible — une livraison est actuellement en cours sur un registre. "
                + "Terminez-la avant de lancer la validation.";
        }
        return null;
    }

    /** Découverte des candidats — même logique exacte que validerCandidats() (USB, chaque BT appairé, chaque TCP connu). */
    public java.util.List<String[]> discoverValidationCandidates() {
        java.util.List<String[]> candidats = new java.util.ArrayList<>();
        candidats.add(new String[]{"USB", "USB"});
        try {
            for (BluetoothDevice d : btBonded) {
                if (d == null) continue;
                String name;
                try { name = d.getName(); } catch (SecurityException se) { name = null; }
                candidats.add(new String[]{"BT: " + (name != null ? name : d.getAddress())
                    + " (" + d.getAddress() + ")", "BT:" + d.getAddress()});
            }
        } catch (Exception ignored) {}
        try {
            com.pa.lcr.lcp.storage.KnownTcpDeviceStore store =
                new com.pa.lcr.lcp.storage.KnownTcpDeviceStore(this);
            org.json.JSONArray known = store.listKnown();
            for (int i = 0; i < known.length(); i++) {
                org.json.JSONObject o = known.optJSONObject(i);
                if (o == null) continue;
                String ip = o.optString("ip", "");
                int port = o.optInt("port", 0);
                if (ip.isEmpty()) continue;
                candidats.add(new String[]{"TCP: " + ip + ":" + port, "TCP:" + ip + ":" + port});
            }
        } catch (Exception ignored) {}
        return candidats;
    }

    /** Annulation coopérative pour une validation lancée depuis RegisterValidationActivity — même drapeau que l'ancien flux. */
    public volatile boolean validationExterneAnnulee = false;

    /** Registres dont les 16 produits ont été reçus pendant la validation en cours — seuls ceux-là sont poussés vers Dataverse. */
    private final java.util.Set<String> serialsProduitsValides =
        java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    /**
     * Exécute la validation sur EXACTEMENT les candidats fournis (jamais
     * tous automatiquement — cases à cocher côté RegisterValidationActivity).
     * Même logique exacte que validerCandidats() (fermeture connexions,
     * suppression tabs, garde livraison active, test un par un,
     * infosSupplementaires/détection débit pour USB) — juste paramétrée
     * par la sélection au lieu de toujours tout tester.
     */
    public void runValidationOnCandidats(java.util.List<String[]> candidatsSelectionnes, ValidationProgressListener listener) {
        String refus = verifierSelectionSansLivraison(candidatsSelectionnes);
        if (refus != null) {
            if (listener != null) listener.onDone(false, refus);
            return;
        }
        // 3 nov 2026 : sessions / tabs / transports portant une livraison en cours = intouchés.
        java.util.List<java.util.Set<String>> protegees =
            com.pa.lcr.lcp.RegisterSessionManager.get(this).sessionsAvecLivraisonActive();
        final java.util.Set<String> clesProtegees = protegees.get(0);
        final java.util.Set<String> seriesProtegees = protegees.get(1);
        if (!clesProtegees.isEmpty()) {
            logMedia1("[VALIDATION-CANDIDATS] livraison en cours sur " + clesProtegees + " : ce média n'est pas touché");
            if (listener != null) runOnUiThread(() -> listener.onPreparationStep("🔒 Livraison en cours sur " + clesProtegees + " — non touché"));
        }
        validationExterneAnnulee = false;
        serialsProduitsValides.clear();
        validationEnCoursDepuisMs = System.currentTimeMillis();
        try {
            com.pa.lcr.lcp.RegisterSessionManager.get(this).closeAllForValidation(clesProtegees);
            android.util.Log.i("MainActivity", "runValidationOnCandidats: toutes les connexions fermées avant validation");
            if (listener != null) runOnUiThread(() -> listener.onPreparationStep("✅ Couche logique (contrôleurs/schedulers) arrêtée"));
        } catch (Exception e) {
            android.util.Log.w("MainActivity", "runValidationOnCandidats: fermeture des connexions ERR: " + e.getMessage());
        }
        try {
            java.util.List<String> tabKeysSnapshot;
            synchronized (tabsByKey) {
                tabKeysSnapshot = new java.util.ArrayList<>(tabsByKey.keySet());
            }
            int gardes = 0;
            for (String tk : tabKeysSnapshot) {
                TabSpec sp = tabsByKey.get(tk);
                boolean garder = sp != null
                    && ((sp.transportKey != null && clesProtegees.contains(sp.transportKey.trim().toUpperCase(java.util.Locale.ROOT)))
                        || (sp.serialId != null && !sp.serialId.trim().isEmpty() && seriesProtegees.contains(sp.serialId.trim())));
                if (garder) { gardes++; continue; }
                removeTabAndFragment(tk, "VALIDATION_MANUELLE");
            }
            android.util.Log.i("MainActivity", "runValidationOnCandidats: " + (tabKeysSnapshot.size() - gardes) + " tab(s) supprimé(s), " + gardes + " gardé(s) (livraison en cours)");
            final int nbTabs = tabKeysSnapshot.size() - gardes;
            if (listener != null) runOnUiThread(() -> listener.onPreparationStep("✅ " + nbTabs + " tab(s) supprimé(s)"));
        } catch (Exception e) {
            android.util.Log.w("MainActivity", "runValidationOnCandidats: suppression des tabs ERR: " + e.getMessage());
        }
        // ✅ AJOUTÉ (9 sept 2026, demande Paul — "confirmer que tous les
        // tab sont supprimés avant de tester") — trouvé, avec certitude :
        // closeAllForValidation() ci-dessus ne fait QUE softClose() (voir
        // LcpLink.softClose() — pose un drapeau, ne touche jamais le vrai
        // port/socket). Le transport physique restait réellement ouvert,
        // cause probable des timeouts BT observés. Ferme maintenant
        // vraiment chaque transport (io.close() via setDisconnected()),
        // avec un vrai compte confirmé — jamais deviné.
        try {
            int fermes = com.pa.lcr.lcp.transport.MediaTransportManager.get(this).closeAllRealTransports(clesProtegees);
            android.util.Log.i("MainActivity", "runValidationOnCandidats: " + fermes + " transport(s) physique(s) réellement fermé(s)");
            if (listener != null) runOnUiThread(() -> listener.onPreparationStep("✅ " + fermes + " transport(s) physique(s) réellement fermé(s) (port/socket)"));
        } catch (Exception e) {
            android.util.Log.w("MainActivity", "runValidationOnCandidats: fermeture transports physiques ERR: " + e.getMessage());
        }
        // Court délai — laisse le système d'exploitation (pile BT/USB)
        // vraiment libérer les sockets/ports avant la première tentative.
        try { Thread.sleep(500); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        if (listener != null) runOnUiThread(() -> listener.onPreparationStep("▶ Démarrage des tests..."));

        new Thread(() -> {
          try {
            for (String[] candidat : candidatsSelectionnes) {
                if (validationExterneAnnulee) {
                    if (listener != null) runOnUiThread(() -> listener.onDone(true, "⛔ Annulé par l'utilisateur — arrêt propre, aucun état de connexion réel n'a été touché."));
                    logMedia1("[VALIDATION-CANDIDATS] Arrêt propre après annulation");
                    return;
                }
                final String label = candidat[0];
                final String candidatKey = candidat[1];
                if (listener != null) runOnUiThread(() -> listener.onCandidatStart(label, candidatKey));
                String resultat = validerUnCandidatLectureSeule(candidatKey, true);
                logMedia1("[VALIDATION-CANDIDATS] " + label + " → " + resultat.replace("\n", " | "));
                final String finalResultat = resultat;
                if (listener != null) runOnUiThread(() -> listener.onCandidatResult(label, candidatKey, finalResultat));
                try { Thread.sleep(200); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }
            if (listener != null) runOnUiThread(() -> listener.onDone(false, "✅ Validation terminée."));
            // ✅ AJOUTÉ (17 sept 2026, demande Paul — "pourquoi je n'ai
            // pas le firmware d'ajouté dans dataverse à quel moment
            // c'est mise à jour") — trouvé : la validation écrivait
            // seulement en local (sync_status=PENDING), sans jamais
            // déclencher elle-même l'envoi vers Dataverse — il fallait
            // attendre un redémarrage, une fin de livraison, ou le
            // bouton "Retour WO" (seuls appels réels à syncAll(), voir
            // LcrDeliverySync.java). Même DeliverySyncScheduler.triggerNow()
            // ne suffit pas : il ne fait que pushPending() (livraisons),
            // jamais le registre. Déclenche maintenant un vrai syncAll()
            // avec un token frais, juste après la validation — best-effort,
            // n'affecte jamais le message "Validation terminée" déjà
            // affiché à l'utilisateur au-dessus.
            try {
                MsalTokenProvider msalValidation = new MsalTokenProvider(MainActivity.this);
                msalValidation.init(new MsalTokenProvider.InitCallback() {
                    @Override public void onReady() {
                        msalValidation.acquireToken(MainActivity.this, new MsalTokenProvider.TokenCallback() {
                            @Override public void onSuccess(String token) {
                                new Thread(() -> {
                                    com.pa.lcrdemo.dataverse.LcrDeliverySync.syncAll(MainActivity.this, token);
                                    // Produits des registres validés (16/16 reçus) — après le registre, jamais hors validation.
                                    try {
                                        com.pa.lcrdemo.dataverse.LcrDeliverySync.pushPendingRegisterProducts(
                                            MainActivity.this, token, new java.util.ArrayList<>(serialsProduitsValides));
                                    } catch (Exception eProd) {
                                        android.util.Log.w("MainActivity", "push produits (post-validation) ERR (non-bloquant): " + eProd.getMessage());
                                    }
                                }).start();
                            }
                            @Override public void onError(Exception e) {
                                android.util.Log.w("MainActivity", "syncAll (post-validation) token ERR (non-bloquant): " + e.getMessage());
                            }
                        });
                    }
                    @Override public void onError(Exception e) {
                        android.util.Log.w("MainActivity", "syncAll (post-validation) MSAL init ERR (non-bloquant): " + e.getMessage());
                    }
                });
            } catch (Exception eSyncValidation) {
                android.util.Log.w("MainActivity", "syncAll (post-validation) ERR (non-bloquant): " + eSyncValidation.getMessage());
            }
          } finally {
              validationEnCoursDepuisMs = 0L;
          }
        }).start();
    }

    private void validerCandidats(TextView resultView, Button btnStart, Button btnCancel) {
        // ✅ AJOUTÉ (28 août 2026, demande Paul — "on devrait aussi
        // empêcher la validation si une livraison est en cours") —
        // vérifie AVANT toute chose, sur tous les registres connus, pas
        // juste celui du tab actif. Bloque net si une livraison coule
        // vraiment quelque part — jamais de compromis sur ce point.
        if (com.pa.lcr.lcp.RegisterSessionManager.get(this).isAnyDeliveryActiveAnywhere()) {
            if (resultView != null) resultView.setText(
                "⛔ Validation impossible — une livraison est actuellement en cours sur un registre. "
                + "Terminez-la avant de lancer la validation.");
            android.util.Log.w("MainActivity", "validerCandidats: refusé — livraison active détectée sur au moins un registre");
            return;
        }
        candidatsAnnules = false;
        validationEnCoursDepuisMs = System.currentTimeMillis(); // ✅ suspend le chien de garde pendant la validation (expire seul après 60s max)
        // ✅ AJOUTÉ (28 août 2026, demande Paul — "je veux avant de
        // démarrer fermer toutes les connexions présentes dans l'apk") —
        // ferme tous les contrôleurs/schedulers actifs avant de tester
        // les candidats — plus aucune connexion existante ne peut entrer
        // en conflit avec les sondes de validation. Une fois
        // validationEnCoursDepuisMs retombé à false (fin normale,
        // annulation, ou expiration 60s), les mécanismes de détection
        // automatique déjà en place (déjà protégés par
        // isValidationEnCours()) recréeront naturellement les
        // connexions et les tabs reprendront.
        try {
            com.pa.lcr.lcp.RegisterSessionManager.get(this).closeAllForValidation();
            android.util.Log.i("MainActivity", "validerCandidats: toutes les connexions fermées avant validation");
        } catch (Exception e) {
            android.util.Log.w("MainActivity", "validerCandidats: fermeture des connexions ERR: " + e.getMessage());
        }
        // ✅ AJOUTÉ (28 août 2026, demande Paul — "on va simplifier ça...
        // on supprime les tabs, on suspend la connexion automatique le
        // temps que la validation puisse terminer ses tests") —
        // closeAllForValidation() ferme le backend (contrôleur/scheduler),
        // mais ne touche jamais l'UI — les tabs restaient visibles,
        // affichant des données figées d'une connexion maintenant fermée.
        // removeTabAndFragment() existe déjà, conçu explicitement pour
        // être réutilisé (voir son propre commentaire du 25 août) — et sa
        // propre logique de reconnexion automatique sur "dernier tab
        // disparu" respecte déjà isValidationEnCours() (posé juste
        // au-dessus), donc aucun risque qu'elle se redéclenche toute
        // seule pendant qu'on vide les tabs un par un ici.
        try {
            java.util.List<String> tabKeysSnapshot;
            synchronized (tabsByKey) {
                tabKeysSnapshot = new java.util.ArrayList<>(tabsByKey.keySet());
            }
            for (String tk : tabKeysSnapshot) {
                removeTabAndFragment(tk, "VALIDATION_MANUELLE");
            }
            android.util.Log.i("MainActivity", "validerCandidats: " + tabKeysSnapshot.size() + " tab(s) supprimé(s) avant validation");
        } catch (Exception e) {
            android.util.Log.w("MainActivity", "validerCandidats: suppression des tabs ERR: " + e.getMessage());
        }
        if (resultView != null) resultView.setText("");
        android.widget.LinearLayout containerCliquables = findViewById(R.id.containerCandidatsCliquables);
        if (containerCliquables != null) containerCliquables.removeAllViews();
        if (btnStart != null) btnStart.setEnabled(false);
        if (btnCancel != null) btnCancel.setVisibility(View.VISIBLE);

        new Thread(() -> {
          try {
            java.util.List<String[]> candidats = new java.util.ArrayList<>(); // {label, type}
            // 1) USB — un seul candidat, présent ou non
            candidats.add(new String[]{"USB", "USB"});
            // 2) Chaque appareil BT appairé
            try {
                for (BluetoothDevice d : btBonded) {
                    if (d == null) continue;
                    String name;
                    try { name = d.getName(); } catch (SecurityException se) { name = null; }
                    candidats.add(new String[]{"BT: " + (name != null ? name : d.getAddress())
                        + " (" + d.getAddress() + ")", "BT:" + d.getAddress()});
                }
            } catch (Exception ignored) {}
            // 3) Chaque appareil TCP déjà connu
            try {
                com.pa.lcr.lcp.storage.KnownTcpDeviceStore store =
                    new com.pa.lcr.lcp.storage.KnownTcpDeviceStore(this);
                org.json.JSONArray known = store.listKnown();
                for (int i = 0; i < known.length(); i++) {
                    org.json.JSONObject o = known.optJSONObject(i);
                    if (o == null) continue;
                    String ip = o.optString("ip", "");
                    int port = o.optInt("port", 0);
                    if (ip.isEmpty()) continue;
                    candidats.add(new String[]{"TCP: " + ip + ":" + port, "TCP:" + ip + ":" + port});
                }
            } catch (Exception ignored) {}

            // ✅ RÉTABLI (20 août 2026, demande Paul — "j'aimais voir la
            // liste des candidats avant, je veux voir chacun des tests par
            // la suite") — la liste complète des candidats réapparaît
            // d'abord, PUIS chaque ligne cliquable (candidat+résultat,
            // mise à jour en direct) s'ajoute en dessous au fur et à
            // mesure — les deux ensemble, pas l'un ou l'autre.
            final String header = "📋 " + candidats.size() + " candidat(s) à valider :\n"
                + candidats.stream().map(c -> "  • " + c[0]).reduce("", (a, b) -> a + b + "\n")
                + "\nRésultat de chaque test ci-dessous :\n";
            runOnUiThread(() -> { if (resultView != null) resultView.setText(header); });

            for (String[] candidat : candidats) {
                if (candidatsAnnules) {
                    final String cancelMsg = "\n⛔ Annulé par l'utilisateur — arrêt propre, "
                        + "aucun état de connexion réel n'a été touché.";
                    runOnUiThread(() -> { if (resultView != null) resultView.append(cancelMsg); });
                    logMedia1("[VALIDATION-CANDIDATS] Arrêt propre après annulation");
                    break;
                }
                final String label = candidat[0];
                final String candidatKey = candidat[1];
                // ✅ AJOUTÉ (20 août 2026) — ligne "en cours" affichée
                // immédiatement (retour visuel pendant l'attente, jusqu'à
                // 4s pour un timeout BT), puis mise à jour en place avec
                // le vrai résultat — jamais une ligne qui apparaît de
                // nulle part seulement à la fin.
                final TextView[] rowRef = {null};
                if (containerCliquables != null) {
                    runOnUiThread(() -> rowRef[0] = ajouterLigneCandidatCliquable(containerCliquables, label, candidatKey, "⏳ en cours..."));
                }
                String resultat = validerUnCandidatLectureSeule(candidatKey, true);
                final String finalResultat = resultat;
                logMedia1("[VALIDATION-CANDIDATS] " + label + " → " + finalResultat.replace("\n", " | "));
                // ✅ ÉLARGI (20 août 2026, demande Paul — "je veux être
                // capable de cliquer sur ça pour voir le détail et ajuster
                // dans le cas qu'il trouve un registre") — TOUS les
                // candidats deviennent cliquables maintenant, pas juste
                // ceux confirmés (✅). Cliquer montre toujours le détail;
                // l'ajustement de vitesse n'apparaît QUE si un registre a
                // vraiment été trouvé (voir ouvrirFenetreChangementDebit).
                runOnUiThread(() -> mettreAJourLigneCandidat(rowRef[0], label, candidatKey, finalResultat));
                if (candidatsAnnules) continue; // sera intercepté au prochain tour de boucle
                try { Thread.sleep(200); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }

            if (!candidatsAnnules) {
                runOnUiThread(() -> { if (resultView != null) resultView.append("\n✅ Validation terminée."); });
            }
            runOnUiThread(() -> {
                if (btnStart != null) btnStart.setEnabled(true);
                if (btnCancel != null) btnCancel.setVisibility(View.GONE);
            });
          } finally {
              validationEnCoursDepuisMs = 0L; // ✅ garanti, même en cas d'exception imprévue
          }
        }).start();
    }

    // ✅ ÉLARGI (20 août 2026, demande Paul — "je veux être capable de
    // cliquer sur ça pour voir le détail et ajuster dans le cas qu'il
    // trouve un registre") — une ligne cliquable par candidat, TOUS les
    // résultats (pas juste confirmés) — couleur selon succès/échec pour
    // rester lisible d'un coup d'œil. Le détail s'affiche toujours au
    // clic; l'ajustement de vitesse n'apparaît que si un registre a
    // vraiment été trouvé (voir ouvrirFenetreChangementDebit). Retourne le
    // TextView créé pour permettre une mise à jour en place ensuite (voir
    // mettreAJourLigneCandidat).
    private TextView ajouterLigneCandidatCliquable(android.widget.LinearLayout container,
                                                 String label, String candidatKey, String resultat) {
        TextView row = new TextView(this);
        row.setTextSize(11f);
        row.setPadding(8, 10, 8, 10);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 4, 0, 0);
        row.setLayoutParams(lp);
        appliquerContenuLigneCandidat(row, label, candidatKey, resultat);
        // ✅ AJOUTÉ (20 août 2026, demande Paul — "je perds le début et je
        // n'arrive plus à remonter") — le contenu grandit dynamiquement
        // pendant que l'utilisateur défile (une ligne ajoutée toutes les
        // quelques secondes) — Android recalcule la mise en page à chaque
        // ajout, ce qui peut faire perdre la position de scroll en plein
        // milieu d'un geste. Fixe explicitement la position avant/après
        // l'ajout pour qu'elle ne bouge jamais toute seule.
        android.widget.ScrollView scroll = findViewById(R.id.scrollValiderCandidatsResult);
        int scrollYAvant = scroll != null ? scroll.getScrollY() : -1;
        container.addView(row);
        if (scroll != null && scrollYAvant >= 0) {
            final android.widget.ScrollView scrollFinal = scroll;
            final int scrollYFinal = scrollYAvant;
            scrollFinal.post(() -> scrollFinal.scrollTo(0, scrollYFinal));
        }
        return row;
    }

    // ✅ AJOUTÉ (20 août 2026) — met à jour EN PLACE une ligne déjà créée
    // (passe de "⏳ en cours..." au vrai résultat), au lieu d'ajouter une
    // deuxième ligne — la ligne apparaît immédiatement au début du test,
    // reste au même endroit visuellement, juste son contenu change.
    private void mettreAJourLigneCandidat(TextView row, String label, String candidatKey, String resultat) {
        if (row == null) return; // filet de sécurité — ne devrait pas arriver (voir ordre FIFO de runOnUiThread)
        // ✅ AJOUTÉ (20 août 2026) — même fixation de scroll que
        // ajouterLigneCandidatCliquable — le texte change de longueur
        // ("⏳ en cours..." → résultat final), donc la hauteur aussi.
        android.widget.ScrollView scroll = findViewById(R.id.scrollValiderCandidatsResult);
        int scrollYAvant = scroll != null ? scroll.getScrollY() : -1;
        appliquerContenuLigneCandidat(row, label, candidatKey, resultat);
        if (scroll != null && scrollYAvant >= 0) {
            final android.widget.ScrollView scrollFinal = scroll;
            final int scrollYFinal = scrollYAvant;
            scrollFinal.post(() -> scrollFinal.scrollTo(0, scrollYFinal));
        }
    }

    private void appliquerContenuLigneCandidat(TextView row, String label, String candidatKey, String resultat) {
        boolean enCours = resultat.startsWith("⏳");
        boolean trouve = resultat.startsWith("✅");
        row.setText((enCours ? "⏳ " : trouve ? "⚙️ " : "ℹ️ ") + label + "  —  " + resultat.replace("\n", " "));
        row.setBackgroundColor(enCours ? 0xFFFFF9C4 : trouve ? 0xFFE8F5E9 : 0xFFF5F5F5);
        row.setOnClickListener(enCours ? null : v -> ouvrirFenetreChangementDebit(label, candidatKey, resultat));
    }

    private void ouvrirFenetreChangementDebit(String label, String candidatKey, String resultatValidation) {
        // ✅ AJOUTÉ (20 août 2026) — candidat non confirmé (absent, timeout,
        // erreur) : montre juste le détail, jamais l'ajustement de vitesse
        // — il n'y a pas de registre réel à ajuster ici.
        if (!resultatValidation.startsWith("✅")) {
            new android.app.AlertDialog.Builder(this)
                .setTitle(label)
                .setMessage(resultatValidation)
                .setPositiveButton("Fermer", null)
                .show();
            return;
        }
        if (!candidatKey.equals("USB")) {
            new android.app.AlertDialog.Builder(this)
                .setTitle("Changement de débit — " + candidatKey)
                .setMessage("Le débit appartient au registre, mais le changer pour ce transport "
                    + "nécessite aussi de reconfigurer le pont BT ou le N-Port séparément "
                    + "(chaque a sa propre configuration, hors du protocole LCP). "
                    + "Voir guide_support_terrain.md, section \"Plan d'action déploiement\".")
                .setPositiveButton("Compris", null)
                .show();
            return;
        }
        // Extrait le débit détecté depuis le texte du résultat, s'il y en a un
        int debitActuel = 19200;
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d{4,6})\\s*baud").matcher(resultatValidation);
            if (m.find()) debitActuel = Integer.parseInt(m.group(1));
        } catch (Exception ignored) {}
        // ✅ CORRIGÉ (build GitHub Actions) — debitActuel est réassigné
        // ci-dessus, donc pas "effectively final" — impossible à référencer
        // directement dans une lambda. Copie finale dédiée pour les lambdas
        // plus bas (bouton Tester).
        final int debitActuelFinal = debitActuel;

        android.widget.LinearLayout layout = new android.widget.LinearLayout(this);
        layout.setOrientation(android.widget.LinearLayout.VERTICAL);
        layout.setPadding(40, 20, 40, 20);

        TextView txtActuel = new TextView(this);
        txtActuel.setText("Débit actuel : " + debitActuel + " bauds");
        txtActuel.setTextSize(14f);
        layout.addView(txtActuel);

        android.widget.Spinner spn = new android.widget.Spinner(this);
        String[] labels = {"57600", "19200", "9600", "4800", "2400"};
        spn.setAdapter(new android.widget.ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, labels));
        int preselect = 1;
        for (int i = 0; i < BAUD_VALUES.length; i++) if (BAUD_VALUES[i] == debitActuel) preselect = i;
        spn.setSelection(preselect);
        android.widget.LinearLayout.LayoutParams lpSpn = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        lpSpn.topMargin = 20;
        spn.setLayoutParams(lpSpn);
        layout.addView(spn);

        TextView txtResult = new TextView(this);
        txtResult.setTextSize(11f);
        txtResult.setPadding(0, 20, 0, 0);
        layout.addView(txtResult);

        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
            .setTitle("Changer le débit — Registre (USB)")
            .setView(layout)
            .setNeutralButton("Tester", null)  // listener custom ci-dessous — lecture seule
            .setPositiveButton("Appliquer", null) // listener custom ci-dessous pour ne pas fermer avant la fin
            .setNegativeButton("Annuler", null)
            .create();
        dialog.show();
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(v ->
            forcerVitesseRegistre(spn.getSelectedItemPosition(), txtResult, dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)));
        // ✅ AJOUTÉ (20 août 2026, demande Paul — "même tester le nouveau
        // baud c'est possible?") — teste le débit choisi SANS envoyer Set
        // Baud au registre — jamais d'écriture réelle. Reconfigure le port
        // local au débit choisi, tente une lecture, remet le port à son
        // débit d'origine ensuite dans TOUS les cas — un vrai test
        // non-destructif, distinct d'"Appliquer" qui écrit pour de vrai.
        dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            int idxChoisi = spn.getSelectedItemPosition();
            if (idxChoisi < 0 || idxChoisi >= BAUD_VALUES.length) return;
            int debitChoisi = BAUD_VALUES[idxChoisi];
            int debitOrigine = debitActuelFinal;
            UsbSerialPort port = UsbSession.getPort();
            if (port == null) { txtResult.setText("❌ Aucun port USB ouvert"); return; }
            android.widget.Button btnTester = dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL);
            btnTester.setEnabled(false);
            txtResult.setText("⏳ Test du débit " + debitChoisi + " (lecture seule, rien n'est écrit au registre)...");
            scanExec.execute(() -> {
                String resFinal;
                try {
                    port.setParameters(debitChoisi, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
                    Thread.sleep(150);
                    com.pa.lcr.lcp.transport.UsbTransportIo io = new com.pa.lcr.lcp.transport.UsbTransportIo(
                            com.pa.lcr.lcp.transport.MediaTransportManager.KEY_USB + ":TEST", port,
                            "Test débit (lecture seule)", 0);
                    com.pa.lcr.lcp.LcpLink probe = new com.pa.lcr.lcp.LcpLink(io, 250, 255, true);
                    byte[] serial = probe.opGetField(80, 1500);
                    resFinal = (serial != null && serial.length > 0)
                        ? "✅ " + debitChoisi + " bauds répond (registre déjà à ce débit, ou compatible)"
                        : "❌ " + debitChoisi + " bauds — aucune réponse";
                } catch (Exception e) {
                    resFinal = "❌ " + debitChoisi + " bauds — " + e.getClass().getSimpleName();
                } finally {
                    // Remet TOUJOURS le port à son débit d'origine — un test ne doit jamais laisser
                    // la connexion dans un état différent de celui d'avant, contrairement à "Appliquer".
                    try { port.setParameters(debitOrigine, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE); } catch (Exception ignored) {}
                }
                final String finalRes = resFinal;
                runOnUiThread(() -> {
                    txtResult.setText(finalRes + "\n(port remis à " + debitOrigine + " — aucune écriture faite au registre)");
                    btnTester.setEnabled(true);
                });
            });
        });
    }

    /** Teste UN candidat, en lecture seule, avec son PROPRE transport temporaire —
     *  jamais celui géré par MediaTransportManager/RegisterSessionManager. Ferme
     *  systématiquement ce qu'elle ouvre, même en cas d'annulation ou d'erreur. */
    /** ✅ AJOUTÉ (11 août 2026, demande Paul — "afficher le #ticket number
     *  et le firmware et le lcrnode") — lit le firmware (Field #60 via
     *  opGetFirmwareVersion) et le #ticket (Field #23, TicketNumber_WM) sur
     *  un LcpLink déjà connecté. Reste strictement en lecture, best-effort
     *  — une lecture qui échoue n'empêche pas d'afficher les autres.
     *  Note : lit Field #23 directement, SANS le repli SaleNumber utilisé
     *  ailleurs dans l'app pour l'affichage normal (celui-ci est un
     *  diagnostic brut, pas l'affichage métier). */
    private String infosSupplementaires(com.pa.lcr.lcp.LcpLink tmp, int node, String baudConfirme) {
        return infosSupplementaires(tmp, node, baudConfirme, null);
    }

    /** @param typeImprimante champ LCP 56 déjà lu (null = le lire ici). Lecture seule. */
    private String infosSupplementaires(com.pa.lcr.lcp.LcpLink tmp, int node, String baudConfirme, Integer typeImprimante) {
        // 3 nov 2026 (demande Paul) : type d'imprimante configuré dans le registre (champ 56) et compensation du
        // produit actif (champs 57, 58, 59). Lectures seules, best-effort : "?" si le registre ne répond pas.
        int prn = (typeImprimante != null) ? typeImprimante : tmp.opGetPrinterType();
        int compType = tmp.opGetCompensationType();
        Float compParam = tmp.opGetCompensationParam();
        Float baseTemp = tmp.opGetBaseTemp();
        String ligneImprimante = "\n  imprimante=" + com.pa.lcr.lcp.LcpLink.printerTypeName(prn)
            + (prn >= 0 ? " (" + prn + ")" : "");
        String ligneCompensation = "\n  compensation (produit actif)=" + com.pa.lcr.lcp.LcpLink.compensationTypeName(compType)
            + (compType >= 0 ? " (" + compType + ")" : "")
            + ", paramètre=" + (compParam != null ? String.valueOf(compParam) : "?")
            + ", temp. de base=" + (baseTemp != null ? String.valueOf(baseTemp) : "?");
        int tReq = tmp.opGetTicketRequired();
        String ligneImpression = "\n  impression obligatoire (#37)="
            + (tReq < 0 ? "?" : (tReq == 2 ? "non — jamais imprimer (2)" : "oui (" + tReq + ")"));
        String calibBrut = tmp.opGetLastCalibrated();
        String ligneCalibration = "\n  dernière calibration (#91)="
            + (calibBrut == null ? "?" : (calibBrut.isEmpty() ? "(vide)" : "\"" + calibBrut + "\""));
        String firmware = "?";
        try { firmware = tmp.opGetFirmwareVersion(); } catch (Exception ignored) {}
        String ticketNo = "?";
        try {
            byte[] raw = tmp.opGetField(23, 3000);
            if (raw != null && raw.length >= 4) {
                long u = ((raw[0] & 0xFFL) << 24) | ((raw[1] & 0xFFL) << 16)
                       | ((raw[2] & 0xFFL) << 8) | (raw[3] & 0xFFL);
                ticketNo = String.valueOf(u);
            }
        } catch (Exception ignored) {}
        // ✅ AJOUTÉ (9 sept 2026, demande Paul — "le détails des tests est
        // aussi pour valider sur quel vitesse le registre répond le
        // mieux") — le débit confirmé (celui qui a vraiment répondu)
        // apparaît maintenant systématiquement, pas seulement quand la
        // détection après échec était nécessaire.
        // ✅ REFORMATÉ (9 sept 2026, demande Paul — "je veux voir le
        // détails du test si on est 19200 ou etc") — lignes distinctes,
        // indentées, au lieu de tout entasser sur une seule ligne "|" —
        // le débit (confirmé ou supposé) saute maintenant aux yeux, pas
        // noyé dans le reste.
        return "\n  node=" + node + "\n  ticket=" + ticketNo + "\n  firmware=" + firmware
            + ligneImprimante + ligneCompensation + ligneImpression + ligneCalibration
            + (baudConfirme != null ? "\n  débit=" + baudConfirme : "");
    }

    /** Une tentative de lecture du #80 pendant le balayage — sert au diagnostic de la validation (lecture seule). */
    private static final class TentativeScan {
        final int node, essai; final long ms; final String issue;
        TentativeScan(int node, int essai, long ms, String issue) { this.node = node; this.essai = essai; this.ms = ms; this.issue = issue; }
    }
    private final java.util.List<TentativeScan> diagScan = java.util.Collections.synchronizedList(new java.util.ArrayList<TentativeScan>());

    /** Classe l'échec d'une tentative : silence (aucune trame valide dans le délai), refus du registre (rc), transport coupé. */
    private static String classerEchecScan(Exception e) {
        String m = e.getMessage() == null ? "" : e.getMessage();
        if (e instanceof com.pa.lcr.lcp.LcpLink.TransportException) return "TRANSPORT";
        if (m.contains("Timeout waiting LCP response")) return "SILENCE";
        if (m.contains("Queued timeout")) return "FILE_ATTENTE";
        int i = m.indexOf("rc=0x");
        if (i >= 0) return "REFUS " + m.substring(i, Math.min(m.length(), i + 7));
        return e.getClass().getSimpleName();
    }

    /**
     * Diagnostic de la validation (demande Paul 23 nov 2026) : par registre trouvé — firmware, essai auquel il a répondu
     * et délai de chaque tentative, 5 lectures de mesure (min/moy/max, échecs), état du registre (delivery status
     * et drapeaux) ; globalement — décompte des échecs par type et nodes ayant répondu de façon anormale (refus rc).
     * Lecture seule (#80, #60, delivery status), jamais d'écriture.
     */
    private String diagnosticScan(com.pa.lcr.lcp.transport.TransportIo io, java.util.List<NodeTrouve> trouves, int[] cfg) {
        StringBuilder sb = new StringBuilder("\n\n  ── Diagnostic du balayage (délai=" + cfg[0] + "ms, essais=" + cfg[1] + ", pause=" + cfg[2] + "ms) ──");
        java.util.List<TentativeScan> copie;
        synchronized (diagScan) { copie = new java.util.ArrayList<>(diagScan); }
        java.util.Map<String, Integer> parType = new java.util.TreeMap<>();
        java.util.Set<Integer> nodesTrouves = new java.util.HashSet<>();
        if (trouves != null) for (NodeTrouve t : trouves) nodesTrouves.add(t.node);
        long totalMs = 0;
        for (TentativeScan t : copie) {
            totalMs += t.ms;
            String k = t.issue.equals("OK") ? "OK" : t.issue;
            Integer c = parType.get(k); parType.put(k, c == null ? 1 : c + 1);
        }
        sb.append("\n  ").append(copie.size()).append(" tentatives en ").append(totalMs).append(" ms — ").append(parType);
        java.util.List<String> anormaux = new java.util.ArrayList<>();
        for (TentativeScan t : copie) {
            if (!t.issue.equals("OK") && !t.issue.equals("SILENCE") && !nodesTrouves.contains(t.node)) {
                anormaux.add("node " + t.node + " essai " + t.essai + " : " + t.issue + " (" + t.ms + "ms)");
            }
        }
        if (!anormaux.isEmpty()) {
            sb.append("\n  ⚠ ").append(anormaux.size()).append(" réponse(s) anormale(s) (le registre a répondu mais autrement qu'attendu) :");
            for (int i = 0; i < Math.min(10, anormaux.size()); i++) sb.append("\n     ").append(anormaux.get(i));
            if (anormaux.size() > 10) sb.append("\n     … +").append(anormaux.size() - 10);
        }
        if (trouves == null || trouves.isEmpty()) {
            sb.append("\n  Aucun node n'a donné de trame valide : câble/pont/débit à vérifier (voir les types ci-dessus).");
            return sb.toString();
        }
        for (NodeTrouve nt : trouves) {
            sb.append("\n\n  node ").append(nt.node).append(" (#série ").append(nt.serial).append(")");
            com.pa.lcr.lcp.LcpLink lien = new com.pa.lcr.lcp.LcpLink(io, nt.node, 255, true);
            String fw = "?";
            try { fw = lien.opGetFirmwareVersion(); } catch (Exception ignored) {}
            sb.append("\n    firmware=").append(fw);
            StringBuilder histo = new StringBuilder();
            for (TentativeScan t : copie) {
                if (t.node != nt.node) continue;
                if (histo.length() > 0) histo.append(" → ");
                histo.append("essai ").append(t.essai).append(" ").append(t.issue).append(" ").append(t.ms).append("ms");
            }
            sb.append("\n    balayage : ").append(histo.length() > 0 ? histo : "?");
            int ok = 0, tot = 5; long min = Long.MAX_VALUE, max = 0, somme = 0;
            java.util.Map<String, Integer> echecs = new java.util.TreeMap<>();
            for (int i = 0; i < tot; i++) {
                if (validationExterneAnnulee) break;
                long t0 = System.currentTimeMillis();
                try {
                    lien.opGetField(80, cfg[0]);
                    long d = System.currentTimeMillis() - t0;
                    ok++; somme += d; min = Math.min(min, d); max = Math.max(max, d);
                } catch (Exception e) {
                    String k = classerEchecScan(e);
                    Integer c = echecs.get(k); echecs.put(k, c == null ? 1 : c + 1);
                }
                if (cfg[2] > 0) { try { Thread.sleep(cfg[2]); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; } }
            }
            sb.append("\n    5 lectures #80 : ").append(ok).append("/").append(tot).append(" réussies");
            if (ok > 0) sb.append(", délai min/moy/max = ").append(min).append("/").append(somme / ok).append("/").append(max).append(" ms");
            if (!echecs.isEmpty()) sb.append(", échecs ").append(echecs);
            try {
                int[] ds = lien.opDeliveryStatus(3000);
                int w = ds[1];
                StringBuilder fl = new StringBuilder();
                if ((w & com.pa.lcr.lcp.LcpLink.DC_TICKET_PENDING) != 0) fl.append(" TICKET_EN_ATTENTE");
                if ((w & com.pa.lcr.lcp.LcpLink.DC_FLOW_ACTIVE) != 0) fl.append(" FLUX_ACTIF");
                if ((w & com.pa.lcr.lcp.LcpLink.DC_DELIVERY_ACTIVE) != 0) fl.append(" LIVRAISON_ACTIVE");
                if ((w & com.pa.lcr.lcp.LcpLink.DC_BEGIN_DELIVERY) != 0) fl.append(" DEBUT_LIVRAISON");
                if ((w & com.pa.lcr.lcp.LcpLink.DC_DATA_ACCESS_ERROR) != 0) fl.append(" ERREUR_ACCES_DONNEES");
                if ((w & com.pa.lcr.lcp.LcpLink.DC_CONFIG_EVENT) != 0) fl.append(" EVENEMENT_CONFIG");
                if ((w & com.pa.lcr.lcp.LcpLink.DC_CALIBRATION_EVENT) != 0) fl.append(" EVENEMENT_CALIBRATION");
                sb.append("\n    état : delivery status=0x").append(Integer.toHexString(w)).append(fl.length() > 0 ? " —" + fl : " — aucun drapeau d'occupation/verrou");
            } catch (Exception e) {
                sb.append("\n    état : delivery status illisible — ").append(classerEchecScan(e)).append(" (registre occupé ou protégé ?)");
            }
        }
        return sb.toString();
    }

    /** Résultat d'un balayage de node réussi — {node, #série}. */
    private static final class NodeTrouve {
        final int node;
        final String serial;
        NodeTrouve(int node, String serial) { this.node = node; this.serial = serial; }
    }

    // ✅ AJOUTÉ (9 sept 2026, demande Paul — "on veut trouver le #serie et
    // le lcrnode, on doit scanner 1 à 250, comme dans l'écran configure
    // dans la section bluetooth") — trouvé, avec Paul : la validation
    // supposait toujours node=250 (adresse d'usine par défaut), jamais
    // garanti sur toute la flotte (déjà noté le 20 août). Même patron
    // exact que le scan LCR-II 1..250 déjà utilisé dans Configure
    // (TF=300ms par node — voir finalizeTcpRegisterTab()/scan BT), pas
    // une nouvelle logique inventée. S'arrête au premier node qui répond.
    private NodeTrouve scannerNodePourSerie(com.pa.lcr.lcp.transport.TransportIo io) {
        return scannerNodePourSerie(io, SCAN_NODE_TIMEOUT_DEFAUT_MS, SCAN_NODE_ESSAIS_DEFAUT, SCAN_NODE_PAUSE_DEFAUT_MS);
    }

    // ✅ AJOUTÉ (19 oct 2026, demande Paul — "ajoute une config de délais et d'essais entre les
    // nodes, car en manuel le registre est détecté mais la validation ne le trouve pas").
    // Valeurs par défaut = comportement d'avant (300 ms, 1 essai, aucune pause). Réglables dans
    // l'écran de validation (RegisterValidationActivity), lues par la validation manuelle seulement
    // (validerUnCandidatLectureSeule avecProduits=true) ; les sondes automatiques gardent les défauts.
    static final String PREF_VAL_SCAN_TIMEOUT_MS = "val_scan_timeout_ms";
    static final String PREF_VAL_SCAN_ESSAIS     = "val_scan_essais";
    static final String PREF_VAL_SCAN_PAUSE_MS   = "val_scan_pause_ms";
    static final int SCAN_NODE_TIMEOUT_DEFAUT_MS = 300;
    static final int SCAN_NODE_ESSAIS_DEFAUT     = 1;
    static final int SCAN_NODE_PAUSE_DEFAUT_MS   = 0;

    /** @return {délai de réponse par tentative (ms), essais par node, pause entre tentatives/nodes (ms)} */
    int[] lireConfigScanNode() {
        int t = SCAN_NODE_TIMEOUT_DEFAUT_MS, e = SCAN_NODE_ESSAIS_DEFAUT, p = SCAN_NODE_PAUSE_DEFAUT_MS;
        try {
            SharedPreferences sp = getSharedPreferences("prefs", MODE_PRIVATE);
            t = sp.getInt(PREF_VAL_SCAN_TIMEOUT_MS, t);
            e = sp.getInt(PREF_VAL_SCAN_ESSAIS, e);
            p = sp.getInt(PREF_VAL_SCAN_PAUSE_MS, p);
        } catch (Exception ignored) {}
        return new int[]{ Math.max(100, Math.min(5000, t)), Math.max(1, Math.min(5, e)), Math.max(0, Math.min(2000, p)) };
    }

    private NodeTrouve scannerNodePourSerie(com.pa.lcr.lcp.transport.TransportIo io,
                                            int timeoutMs, int essaisParNode, int pauseMs) {
        for (int node = 1; node <= 250; node++) {
            for (int essai = 1; essai <= essaisParNode; essai++) {
                if (validationExterneAnnulee) return null;
                try {
                    com.pa.lcr.lcp.LcpLink tmp = new com.pa.lcr.lcp.LcpLink(io, node, 255, true);
                    byte[] raw = tmp.opGetField(80, timeoutMs);
                    String serial = decodeSerialBytes(raw);
                    if (serial != null && !serial.trim().isEmpty()) {
                        logMedia1("[VALIDATION-SCAN] node=" + node + " trouvé à l'essai " + essai + "/" + essaisParNode
                            + " (délai=" + timeoutMs + "ms, pause=" + pauseMs + "ms)");
                        return new NodeTrouve(node, serial);
                    }
                } catch (Exception ignored) {}
                // Pause entre deux tentatives (même node) et entre deux nodes.
                if (pauseMs > 0 && !(node == 250 && essai == essaisParNode)) {
                    try { Thread.sleep(pauseMs); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return null; }
                }
            }
        }
        logMedia1("[VALIDATION-SCAN] aucun node n'a répondu (250 nodes, délai=" + timeoutMs
            + "ms, essais=" + essaisParNode + ", pause=" + pauseMs + "ms)");
        return null;
    }

    // ✅ AJOUTÉ (10 nov 2026, demande Paul — "la validation doit continuer jusqu'à 250 car il peut y avoir plus d'un
    // compteur") — même balayage que scannerNodePourSerie(), mais NE S'ARRÊTE PAS au premier node qui répond :
    // les 250 nodes sont tous sondés et chaque registre trouvé est retourné (ordre croissant des nodes).
    private java.util.List<NodeTrouve> scannerTousLesNodes(com.pa.lcr.lcp.transport.TransportIo io,
                                                           int timeoutMs, int essaisParNode, int pauseMs) {
        java.util.List<NodeTrouve> trouves = new java.util.ArrayList<>();
        diagScan.clear();
        for (int node = 1; node <= 250; node++) {
            boolean trouveCeNode = false;
            for (int essai = 1; essai <= essaisParNode && !trouveCeNode; essai++) {
                if (validationExterneAnnulee) return trouves;
                final long tTent = System.currentTimeMillis();
                try {
                    com.pa.lcr.lcp.LcpLink tmp = new com.pa.lcr.lcp.LcpLink(io, node, 255, true);
                    byte[] raw = tmp.opGetField(80, timeoutMs);
                    String serial = decodeSerialBytes(raw);
                    if (serial != null && !serial.trim().isEmpty()) {
                        diagScan.add(new TentativeScan(node, essai, System.currentTimeMillis() - tTent, "OK"));
                        logMedia1("[VALIDATION-SCAN] node=" + node + " trouvé à l'essai " + essai + "/" + essaisParNode
                            + " (délai=" + timeoutMs + "ms, pause=" + pauseMs + "ms) — le balayage continue jusqu'à 250");
                        trouves.add(new NodeTrouve(node, serial));
                        trouveCeNode = true;
                    } else {
                        diagScan.add(new TentativeScan(node, essai, System.currentTimeMillis() - tTent, "SERIE_VIDE"));
                    }
                } catch (Exception eTent) {
                    diagScan.add(new TentativeScan(node, essai, System.currentTimeMillis() - tTent, classerEchecScan(eTent)));
                }
                if (!trouveCeNode && pauseMs > 0 && !(node == 250 && essai == essaisParNode)) {
                    try { Thread.sleep(pauseMs); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return trouves; }
                }
            }
        }
        if (trouves.isEmpty()) {
            logMedia1("[VALIDATION-SCAN] aucun node n'a répondu (250 nodes, délai=" + timeoutMs
                + "ms, essais=" + essaisParNode + ", pause=" + pauseMs + "ms)");
        } else {
            logMedia1("[VALIDATION-SCAN] " + trouves.size() + " registre(s) trouvé(s) sur 250 nodes");
        }
        return trouves;
    }

    /**
     * Détail COMPLET des registres 2, 3… trouvés par le balayage des 250 nodes — même contenu que le premier :
     * fiche locale (RegistreStore, d'où part la synchro Dataverse), firmware, infos supplémentaires et, pour la
     * validation manuelle, scan des 16 produits (register_products).
     */
    private String lignesAutresNodes(com.pa.lcr.lcp.transport.TransportIo io, String candidatKey,
                                     java.util.List<NodeTrouve> tous, String baudTxt, boolean avecProduits) {
        if (tous == null || tous.size() < 2) return "";
        StringBuilder sb = new StringBuilder("\n\n⚠ " + tous.size() + " registres sur ce transport");
        for (int i = 1; i < tous.size(); i++) {
            NodeTrouve t = tous.get(i);
            sb.append("\n\n── Registre ").append(i + 1).append(" — node ").append(t.node).append(" ──");
            try {
                long t1 = System.currentTimeMillis();
                com.pa.lcr.lcp.LcpLink tmp = new com.pa.lcr.lcp.LcpLink(io, t.node, 255, true);
                String fw = null;
                try { fw = tmp.opGetFirmwareVersion(); } catch (Exception ignored) {}
                final int prn = tmp.opGetPrinterType();
                lireEtatRegistreValidation(tmp);
                enregistrerRegistreDepuisValidation(candidatKey, t.node, t.serial, fw, prn);
                String produits = avecProduits ? scannerProduitsPourValidation(tmp, t.node, t.serial) : "";
                sb.append("\n✅ Présent — #série=").append(t.serial)
                  .append(" (").append(System.currentTimeMillis() - t1).append("ms)")
                  .append(infosSupplementaires(tmp, t.node, baudTxt, prn))
                  .append(produits);
            } catch (Exception e) {
                sb.append("\n⚠ #série=").append(t.serial).append(" — détail incomplet : ")
                  .append(e.getClass().getSimpleName()).append(": ").append(e.getMessage());
            }
        }
        return sb.toString();
    }

    private String validerUnCandidatLectureSeule(String candidatKey) {
        return validerUnCandidatLectureSeule(candidatKey, false);
    }

    /**
     * @param avecProduits true UNIQUEMENT pour la validation manuelle
     *        (Configurer → Démarrer la validation) — ajoute le scan des 16
     *        produits du registre trouvé. Les appelants automatiques
     *        (ex. probeKnownTransportsForLostRegister) passent par
     *        l'ancienne signature : jamais de scan produits sans demande.
     */
    private String validerUnCandidatLectureSeule(String candidatKey, boolean avecProduits) {
        long t0 = System.currentTimeMillis();
        // Config de balayage des nodes (délai / essais / pause) : validation manuelle seulement.
        final int[] cfgScan = avecProduits
            ? lireConfigScanNode()
            : new int[]{SCAN_NODE_TIMEOUT_DEFAUT_MS, SCAN_NODE_ESSAIS_DEFAUT, SCAN_NODE_PAUSE_DEFAUT_MS};
        final String cfgTxt = "délai=" + cfgScan[0] + "ms, essais=" + cfgScan[1] + ", pause=" + cfgScan[2] + "ms";
        if (candidatKey.equals("USB")) {
            // Réutilise le port déjà ouvert par l'app s'il existe — ne touche à
            // rien d'autre. Si aucun n'est ouvert, signale l'absence sans tenter
            // d'en ouvrir un nouveau (une vraie ouverture appartient au flux de
            // connexion normal, pas à cette validation en lecture seule).
            if (usbPort == null) return "❌ Absent — aucun appareil USB détecté/ouvert";
            try {
                com.pa.lcr.lcp.transport.TransportIo io = (mediaTransportManager != null)
                    ? mediaTransportManager.getByKey("USB") : null;
                if (io == null || !io.isOpen()) return "❌ Absent — port USB non ouvert";
                java.util.List<NodeTrouve> tousUsb = scannerTousLesNodes(io, cfgScan[0], cfgScan[1], cfgScan[2]);
                NodeTrouve trouve = tousUsb.isEmpty() ? null : tousUsb.get(0);
                long ms = System.currentTimeMillis() - t0;
                if (trouve != null) {
                    com.pa.lcr.lcp.LcpLink tmp = new com.pa.lcr.lcp.LcpLink(io, trouve.node, 255, true);
                    String fwUsb = null;
                    try { fwUsb = tmp.opGetFirmwareVersion(); } catch (Exception ignored) {}
                    final int prn_fwUsb = tmp.opGetPrinterType();
                    lireEtatRegistreValidation(tmp);
                    enregistrerRegistreDepuisValidation("USB", trouve.node, trouve.serial, fwUsb, prn_fwUsb);
                    // Scan produits AVANT la détection de débit (qui peut changer le baud du port).
                    String ligneProduits = avecProduits ? scannerProduitsPourValidation(tmp, trouve.node, trouve.serial) : "";
                    String detailBauds = "";
                    if (usbPort != null) {
                        java.util.List<String> lignesBaud = detecterBaudDetaille(usbPort, trouve.node);
                        detailBauds = "\n  Débits testés :\n" + String.join("\n", lignesBaud);
                    }
                    return "✅ Présent — #série=" + trouve.serial + " (" + ms + "ms)" + infosSupplementaires(tmp, trouve.node, "19200 (confirmé — port app)", prn_fwUsb) + ligneProduits + detailBauds + lignesAutresNodes(io, "USB", tousUsb, "19200 (confirmé — port app)", avecProduits) + diagnosticScan(io, tousUsb, cfgScan);
                }
                // ✅ AJOUTÉ (20 août 2026, demande Paul — "ajouter dans la
                // validation la détection du baud rate") — au lieu de
                // deviner "mauvais débit probable", cherche VRAIMENT via
                // detecterBaudSurPort(). USB seulement — le seul transport
                // où le débit peut être vérifié/changé de cette façon.
                if (usbPort != null) {
                    java.util.List<String> lignesBaud = detecterBaudDetaille(usbPort, 250);
                    String detail = "\n  Débits testés :\n" + String.join("\n", lignesBaud);
                    boolean unTrouve = lignesBaud.stream().anyMatch(l -> l.contains("✅"));
                    if (unTrouve) {
                        return "⚠ Présent mais débit incorrect (assumé 19200, " + ms + "ms)" + detail
                                + "\n  → utilise \"Forcer la vitesse\" pour corriger";
                    }
                }
                return "⚠ Présent mais silencieux (" + ms + "ms) — débit introuvable parmi "
                        + java.util.Arrays.toString(BAUD_DETECT_ORDER) + diagnosticScan(io, tousUsb, cfgScan);
            } catch (Exception e) {
                return "❌ Erreur — " + e.getClass().getSimpleName() + ": " + e.getMessage();
            }
        }
        if (candidatKey.startsWith("BT:")) {
            String mac = candidatKey.substring(3);
            android.bluetooth.BluetoothDevice dev;
            try {
                android.bluetooth.BluetoothAdapter adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
                dev = adapter != null ? adapter.getRemoteDevice(mac) : null;
            } catch (Exception e) {
                return "❌ Erreur — adresse invalide";
            }
            if (dev == null) return "❌ Absent — appareil introuvable";
            final android.bluetooth.BluetoothSocket[] sockHolder = {null};
            try {
                java.util.UUID sppUuid = java.util.UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
                // ✅ ALIGNÉ SUR LA CONNEXION MANUELLE (19 oct 2026, demande Paul — "manuellement ça
                // fonctionne, la validation ne trouve pas le registre") : même ouverture que
                // btConnectSelected() — cancelDiscovery() d'abord (la discovery casse le RFCOMM),
                // puis socket RFCOMM NON sécurisé, avec repli sur le socket sécurisé seulement si
                // le non sécurisé n'est pas supporté. Avant : socket sécurisé, sans cancelDiscovery().
                try {
                    android.bluetooth.BluetoothAdapter adBt = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
                    if (adBt != null) adBt.cancelDiscovery();
                } catch (Exception ignoredDisc) {}
                try {
                    sockHolder[0] = dev.createInsecureRfcommSocketToServiceRecord(sppUuid);
                } catch (Exception insecureNotSupported) {
                    sockHolder[0] = dev.createRfcommSocketToServiceRecord(sppUuid);
                }
                // ✅ CORRIGÉ (20 août 2026, demande Paul — "il arrête au
                // premier bt pourquoi ne continue-t-il pas") — trouvé :
                // BluetoothSocket.connect() n'a AUCUNE limite de temps
                // intégrée. Un appareil appairé mais hors portée/éteint
                // bloque cet appel INDÉFINIMENT, sans jamais lancer
                // d'exception — la boucle de validation n'avançait donc
                // jamais au candidat suivant, pas un crash, un vrai blocage
                // silencieux. Timeout forcé ici : connect() dans un thread
                // séparé, join() limité à 4s, fermeture forcée du socket
                // si ça dépasse (interrompt le connect() bloqué).
                final Exception[] connectErr = {null};
                Thread connectThread = new Thread(() -> {
                    try { sockHolder[0].connect(); }
                    catch (Exception e) { connectErr[0] = e; }
                });
                connectThread.start();
                connectThread.join(4000);
                if (connectThread.isAlive()) {
                    try { sockHolder[0].close(); } catch (Exception ignored) {}
                    return "❌ Absent/injoignable — timeout connexion (4s, appairé mais hors portée probable)";
                }
                if (connectErr[0] != null) throw connectErr[0];
                android.bluetooth.BluetoothSocket sock = sockHolder[0];
                // IMPRIMANTE (30 oct 2026, demande Paul) : on veut seulement savoir si elle est ACTIVE. La connexion vient
                // de réussir : on s'arrête là, AUCUNE commande envoyée (le balayage LCP des 250 nodes ci-dessous ferait
                // réagir une Brother PJ ou RJ : même problème que celui corrigé pour le deep link au commit 771c6e8).
                if (estImprimanteBt(dev)) {
                    return "🖨 Imprimante — active (connexion établie), aucune commande envoyée";
                }
                com.pa.lcr.lcp.transport.BtSppTransportIo tmpIo = new com.pa.lcr.lcp.transport.BtSppTransportIo(
                    "BT:" + mac, sock, sock.getInputStream(), sock.getOutputStream(),
                    "Validation candidat BT:" + mac, System.currentTimeMillis());
                java.util.List<NodeTrouve> tousBt = scannerTousLesNodes(tmpIo, cfgScan[0], cfgScan[1], cfgScan[2]);
                NodeTrouve trouve = tousBt.isEmpty() ? null : tousBt.get(0);
                long ms = System.currentTimeMillis() - t0;
                if (trouve != null) {
                    com.pa.lcr.lcp.LcpLink tmp = new com.pa.lcr.lcp.LcpLink(tmpIo, trouve.node, 255, true);
                    String fwBt = null;
                    try { fwBt = tmp.opGetFirmwareVersion(); } catch (Exception ignored) {}
                    final int prn_fwBt = tmp.opGetPrinterType();
                    lireEtatRegistreValidation(tmp);
                    enregistrerRegistreDepuisValidation(candidatKey, trouve.node, trouve.serial, fwBt, prn_fwBt);
                    String ligneProduitsBt = avecProduits ? scannerProduitsPourValidation(tmp, trouve.node, trouve.serial) : "";
                    return "✅ Présent — #série=" + trouve.serial + " (" + ms + "ms)" + infosSupplementaires(tmp, trouve.node, "pont supposé 19200 côté série — réponse valide obtenue, jamais mesuré directement par l'app (RFCOMM)", prn_fwBt) + ligneProduitsBt + lignesAutresNodes(tmpIo, candidatKey, tousBt, "pont supposé 19200 côté série — réponse valide obtenue, jamais mesuré directement par l'app (RFCOMM)", avecProduits) + diagnosticScan(tmpIo, tousBt, cfgScan);
                }
                return "⚠ Présent mais silencieux (" + ms + "ms, 250 nodes balayés ; " + cfgTxt + ") — débit du pont BT à vérifier séparément (voir guide)" + diagnosticScan(tmpIo, tousBt, cfgScan);
            } catch (Exception e) {
                return "❌ Absent/injoignable — " + e.getClass().getSimpleName() + ": " + e.getMessage();
            } finally {
                if (sockHolder[0] != null) { try { sockHolder[0].close(); } catch (Exception ignored) {} }
            }
        }
        if (candidatKey.startsWith("TCP:")) {
            String[] parts = candidatKey.substring(4).split(":");
            if (parts.length != 2) return "❌ Erreur — format IP:port invalide";
            java.net.Socket sock = null;
            try {
                sock = new java.net.Socket();
                sock.connect(new java.net.InetSocketAddress(parts[0], Integer.parseInt(parts[1])), 3000);
                String tcpKey = com.pa.lcr.lcp.transport.TcpTransportIo.tcpKey(parts[0], Integer.parseInt(parts[1]));
                com.pa.lcr.lcp.transport.TcpTransportIo tmpIo = new com.pa.lcr.lcp.transport.TcpTransportIo(
                    tcpKey, sock, sock.getInputStream(), sock.getOutputStream(),
                    "Validation candidat " + tcpKey, System.currentTimeMillis());
                java.util.List<NodeTrouve> tousTcp = scannerTousLesNodes(tmpIo, cfgScan[0], cfgScan[1], cfgScan[2]);
                NodeTrouve trouve = tousTcp.isEmpty() ? null : tousTcp.get(0);
                long ms = System.currentTimeMillis() - t0;
                if (trouve != null) {
                    com.pa.lcr.lcp.LcpLink tmp = new com.pa.lcr.lcp.LcpLink(tmpIo, trouve.node, 255, true);
                    String fwTcp = null;
                    try { fwTcp = tmp.opGetFirmwareVersion(); } catch (Exception ignored) {}
                    final int prn_fwTcp = tmp.opGetPrinterType();
                    lireEtatRegistreValidation(tmp);
                    enregistrerRegistreDepuisValidation(candidatKey, trouve.node, trouve.serial, fwTcp, prn_fwTcp);
                    String ligneProduitsTcp = avecProduits ? scannerProduitsPourValidation(tmp, trouve.node, trouve.serial) : "";
                    return "✅ Présent — #série=" + trouve.serial + " (" + ms + "ms)" + infosSupplementaires(tmp, trouve.node, "N-Port supposé 19200 côté série — réponse valide obtenue, jamais mesuré directement par l'app (TCP)", prn_fwTcp) + ligneProduitsTcp + lignesAutresNodes(tmpIo, candidatKey, tousTcp, "N-Port supposé 19200 côté série — réponse valide obtenue, jamais mesuré directement par l'app (TCP)", avecProduits) + diagnosticScan(tmpIo, tousTcp, cfgScan);
                }
                return "⚠ Présent mais silencieux (" + ms + "ms, 250 nodes balayés ; " + cfgTxt + ") — mauvais débit probable" + diagnosticScan(tmpIo, tousTcp, cfgScan);
            } catch (Exception e) {
                return "❌ Absent/injoignable — " + e.getClass().getSimpleName() + ": " + e.getMessage();
            } finally {
                if (sock != null) { try { sock.close(); } catch (Exception ignored) {} }
            }
        }
        return "❌ Type de candidat inconnu";
    }

    /**
     * ✅ AJOUTÉ (17 sept 2026, demande Paul) — enregistre/met à jour la
     * fiche registre locale, uniquement depuis ce flux de validation
     * manuelle (Configurer → Démarrer la validation) — c'est le seul
     * endroit où l'app lit ensemble transport, #série, lcrnode ET
     * firmware au même moment. Best-effort, jamais bloquant pour
     * l'affichage du résultat de validation.
     */
    /** État du registre lu pendant la validation en cours (compensation, #37, #91) — consommé par
     *  enregistrerRegistreDepuisValidation. La validation teste un candidat à la fois. */
    private volatile com.pa.lcr.lcp.storage.RegistreStore.EtatRegistre etatRegistreValidation;

    /** ✅ AJOUTÉ (10 déc. 2026, demande Paul) — lit, en lecture seule, ce qui doit partir dans Dataverse avec la fiche
     *  registre : compensation du produit actif (#57, #58, #59), TicketRequired (#37) et dernière calibration (#91).
     *  Best-effort : une lecture qui échoue laisse le champ à null (valeur déjà connue conservée). */
    private void lireEtatRegistreValidation(com.pa.lcr.lcp.LcpLink tmp) {
        com.pa.lcr.lcp.storage.RegistreStore.EtatRegistre e = new com.pa.lcr.lcp.storage.RegistreStore.EtatRegistre();
        try { int v = tmp.opGetCompensationType(); if (v >= 0) e.compensationType = v; } catch (Exception ignored) {}
        try { Float f = tmp.opGetCompensationParam(); if (f != null) e.compensationParam = new java.math.BigDecimal(Float.toString(f)).doubleValue(); } catch (Exception ignored) {}
        try { Float f = tmp.opGetBaseTemp(); if (f != null) e.tempBase = new java.math.BigDecimal(Float.toString(f)).doubleValue(); } catch (Exception ignored) {}
        try { int v = tmp.opGetTicketRequired(); if (v >= 0) e.ticketRequired = v; } catch (Exception ignored) {}
        try { e.calibrationRegistre = tmp.opGetLastCalibrated(); } catch (Exception ignored) {}
        etatRegistreValidation = e;
    }

    private void enregistrerRegistreDepuisValidation(String candidatKey, int node, String serial,
                                                       String firmware) {
        enregistrerRegistreDepuisValidation(candidatKey, node, serial, firmware, null);
    }

    private void enregistrerRegistreDepuisValidation(String candidatKey, int node, String serial,
                                                       String firmware, Integer typeImprimante) {
        try {
            String btAddr = null, btNom = null, ipAddr = null;
            Integer ipPort = null, transportPrefere = null;
            if (candidatKey.startsWith("BT:")) {
                btAddr = candidatKey.substring(3);
                transportPrefere = com.pa.lcr.lcp.storage.RegistreStore.TRANSPORT_BT;
                // ✅ CORRIGÉ (18 sept 2026, demande Paul — "manque le nom
                // du bt") — trouvé : btNom n'était jamais rempli pour le
                // cas BT (seulement pour USB). Récupère maintenant le vrai
                // nom d'appareil Bluetooth déjà connu de MediaTransportManager
                // (BluetoothDevice.getName(), ex. "SD1000V2.0.8.8.8772A1-TEST")
                // — jamais une nouvelle communication, juste une valeur déjà
                // en cache depuis la connexion.
                try {
                    String vraiNomBt = com.pa.lcr.lcp.transport.MediaTransportManager.get(this)
                        .getBtDeviceNameForMac(btAddr);
                    if (vraiNomBt != null && !vraiNomBt.trim().isEmpty()) btNom = vraiNomBt.trim();
                } catch (Exception ignoredNomBt) {}
            } else if (candidatKey.startsWith("TCP:")) {
                String[] parts = candidatKey.substring(4).split(":");
                ipAddr = parts.length > 0 ? parts[0] : null;
                if (parts.length > 1) { try { ipPort = Integer.parseInt(parts[1]); } catch (Exception ignored) {} }
                transportPrefere = com.pa.lcr.lcp.storage.RegistreStore.TRANSPORT_TCP;
            } else if (candidatKey.equals("USB")) {
                // Valeur Dataverse filgo_transportprefere pour USB pas encore
                // confirmée (seules TRANSPORT_BT et TRANSPORT_TCP ont été vues
                // dans un export réel) — laissée null plutôt que de deviner.
                btNom = "USB";
            }
            if (serial != null && !serial.trim().isEmpty()) {
                new com.pa.lcr.lcp.storage.RegistreStore(getApplicationContext())
                    .upsertDepuisValidation(serial, node, btAddr, btNom, ipAddr, ipPort, transportPrefere, firmware, typeImprimante,
                        etatRegistreValidation);
            }
        } catch (Exception e) {
            android.util.Log.w("MainActivity", "enregistrerRegistreDepuisValidation ERR (non-bloquant): " + e.getMessage());
        }
        finally { etatRegistreValidation = null; }
    }

    /**
     * ✅ AJOUTÉ (9 oct 2026, demande Paul — "nous ayons la vérité du
     * registre pour les produits") — scan STRICT des 16 slots du registre
     * qui vient d'être trouvé, appelé UNIQUEMENT par la validation manuelle
     * (Configurer → Démarrer la validation, voir avecProduits). Règle :
     *  - il faut recevoir les 16 slots ; sinon on reprend les slots
     *    manquants, 3 tentatives au total ;
     *  - toujours 16/16 → mise à jour de register_products (local) ;
     *  - incomplet après 3 tentatives → RIEN n'est écrit pour ce registre
     *    et l'erreur est loguée dans Support (LogBus.err) ;
     *  - jamais de scan si livraison active ou ticket en attente sur le
     *    registre (le scan change le produit courant, champ #0) ;
     *  - le produit courant (#0) est TOUJOURS remis à sa valeur d'origine.
     * Un slot vide (description, code et type vides) est NORMAL : il est
     * enregistré tel quel (vide / -1), jamais traité comme une erreur. Un
     * refus du registre (rc=0xNN) sur #11, #1 ou #94 compte comme "reçu,
     * vide" (champ non applicable) ; seuls une perte de communication
     * (timeout, coupure) ou un refus sur #0 (sélection du slot) rendent
     * le slot non reçu.
     *
     * @return ligne à ajouter au résultat de validation (commence par "\n")
     */
    private String scannerProduitsPourValidation(com.pa.lcr.lcp.LcpLink lien, int node, String serial) {
        final int NB_SLOTS = 16;
        final int MAX_TENTATIVES = 3;
        final int TO_MS = 5000;
        final String TAG = "[VALIDATION-PRODUITS]";
        try {
            // 1. Garde registre : livraison active ou ticket en attente → pas de scan.
            int[] ds = null;
            Exception errStatut = null;
            for (int t = 1; t <= MAX_TENTATIVES && ds == null; t++) {
                try { ds = lien.opDeliveryStatus(TO_MS); } catch (Exception e) { errStatut = e; }
            }
            if (ds == null) {
                com.pa.lcr.lcp.log.LogBus.err(node, "Validation.produits",
                    new java.io.IOException("serial=" + serial + " — état livraison illisible après "
                        + MAX_TENTATIVES + " tentatives, scan produits non fait: "
                        + (errStatut != null ? errStatut.getMessage() : "?")));
                return "\n  produits: ⚠ non scannés — état du registre illisible (voir log Support)";
            }
            if ((ds[1] & com.pa.lcr.lcp.LcpLink.DC_DELIVERY_ACTIVE) != 0
                    || (ds[1] & com.pa.lcr.lcp.LcpLink.DC_TICKET_PENDING) != 0) {
                com.pa.lcr.lcp.log.LogBus.api(node, TAG + " serial=" + serial
                    + " — scan sauté (livraison active ou ticket en attente, delStatus=0x"
                    + Integer.toHexString(ds[1]) + ")");
                return "\n  produits: ⚠ non scannés — livraison active ou ticket en attente sur le registre";
            }

            // 2. Produit courant d'origine (à restaurer dans tous les cas).
            int idxOrigine = -1;
            Exception errOrigine = null;
            for (int t = 1; t <= MAX_TENTATIVES && idxOrigine < 0; t++) {
                try {
                    byte[] cur = lien.opGetField(0, TO_MS);
                    idxOrigine = (cur != null && cur.length > 0) ? (cur[0] & 0xFF) : 0;
                } catch (Exception e) { errOrigine = e; }
            }
            if (idxOrigine < 0) {
                com.pa.lcr.lcp.log.LogBus.err(node, "Validation.produits",
                    new java.io.IOException("serial=" + serial + " — produit courant (#0) illisible après "
                        + MAX_TENTATIVES + " tentatives, scan produits non fait: "
                        + (errOrigine != null ? errOrigine.getMessage() : "?")));
                return "\n  produits: ⚠ non scannés — produit courant illisible (voir log Support)";
            }

            // 3. Lecture des 16 slots, reprise des seuls slots manquants.
            final com.pa.lcr.lcp.LcpLink.ProductScanResult[] recus =
                new com.pa.lcr.lcp.LcpLink.ProductScanResult[NB_SLOTS];
            final String[] derniereErreur = new String[NB_SLOTS];
            final boolean[] refuses = new boolean[NB_SLOTS]; // slot que le registre refuse de sélectionner (non configuré)
            boolean annule = false;
            try {
                for (int tentative = 1; tentative <= MAX_TENTATIVES && !annule; tentative++) {
                    for (int idx = 0; idx < NB_SLOTS; idx++) {
                        if (recus[idx] != null) continue;
                        if (validationExterneAnnulee || candidatsAnnules) { annule = true; break; }
                        String desc = null, code = "";
                        int type = -1;
                        try {
                            try {
                                lien.opSetField(0, new byte[]{(byte) idx});
                            } catch (java.io.IOException eSel) {
                                // Le registre répond mais refuse de sélectionner ce slot (ex. rc=0x71 observé
                                // sur les slots 5 à 16 d'un registre qui n'en configure que 4) : slot non
                                // configuré = VIDE, pas une erreur (même traitement que le scan du tab).
                                if (eSel instanceof com.pa.lcr.lcp.LcpLink.TransportException
                                        || eSel.getMessage() == null || !eSel.getMessage().contains(" rc=0x")) throw eSel;
                                recus[idx] = new com.pa.lcr.lcp.LcpLink.ProductScanResult(idx + 1, "", "", -1);
                                refuses[idx] = true;
                                derniereErreur[idx] = null;
                                com.pa.lcr.lcp.log.LogBus.api(node, TAG + " serial=" + serial + " slot=" + (idx + 1)
                                    + " sélection refusée par le registre (" + eSel.getMessage() + ") → slot non configuré, compté vide");
                                continue;
                            }
                            try { Thread.sleep(80); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                            // Un slot vide est NORMAL (pas une erreur) : le registre peut répondre
                            // vide OU refuser le champ (rc=0xNN) → "reçu, vide". Seule une perte
                            // de communication (timeout, coupure) rend le slot non reçu.
                            desc = "";
                            try {
                                byte[] f11 = lien.opGetField(11, TO_MS);
                                if (f11 != null && f11.length > 0)
                                    desc = new String(f11, java.nio.charset.StandardCharsets.US_ASCII).replace("\0", "").trim();
                            } catch (java.io.IOException e11) {
                                if (e11 instanceof com.pa.lcr.lcp.LcpLink.TransportException
                                        || e11.getMessage() == null || !e11.getMessage().contains(" rc=0x")) throw e11;
                                com.pa.lcr.lcp.log.LogBus.api(node, TAG + " serial=" + serial + " slot=" + (idx + 1)
                                    + " #11 refusé par le registre (" + e11.getMessage() + ") → compté vide");
                            }
                            try {
                                byte[] f1 = lien.opGetField(1, TO_MS);
                                if (f1 != null && f1.length > 0)
                                    code = new String(f1, java.nio.charset.StandardCharsets.US_ASCII).replace("\0", "").trim();
                            } catch (java.io.IOException e1) {
                                if (e1 instanceof com.pa.lcr.lcp.LcpLink.TransportException
                                        || e1.getMessage() == null || !e1.getMessage().contains(" rc=0x")) throw e1;
                                com.pa.lcr.lcp.log.LogBus.api(node, TAG + " serial=" + serial + " slot=" + (idx + 1)
                                    + " #1 refusé par le registre (" + e1.getMessage() + ") → compté vide");
                            }
                            try {
                                byte[] f94 = lien.opGetField(94, TO_MS);
                                if (f94 != null && f94.length > 0) type = f94[0] & 0xFF;
                            } catch (java.io.IOException e94) {
                                if (e94 instanceof com.pa.lcr.lcp.LcpLink.TransportException
                                        || e94.getMessage() == null || !e94.getMessage().contains(" rc=0x")) throw e94;
                                com.pa.lcr.lcp.log.LogBus.api(node, TAG + " serial=" + serial + " slot=" + (idx + 1)
                                    + " #94 refusé par le registre (" + e94.getMessage() + ") → compté absent");
                            }
                            recus[idx] = new com.pa.lcr.lcp.LcpLink.ProductScanResult(idx + 1, desc, code, type);
                            derniereErreur[idx] = null;
                            com.pa.lcr.lcp.log.LogBus.api(node, TAG + " serial=" + serial + " slot=" + (idx + 1)
                                + " desc='" + desc + "' code='" + code + "' type=" + type
                                + (tentative > 1 ? " (tentative " + tentative + ")" : ""));
                        } catch (Exception e) {
                            derniereErreur[idx] = e.getClass().getSimpleName() + ": " + e.getMessage();
                            com.pa.lcr.lcp.log.LogBus.api(node, TAG + " serial=" + serial + " slot=" + (idx + 1)
                                + " non reçu (tentative " + tentative + "/" + MAX_TENTATIVES + ") — " + derniereErreur[idx]);
                        }
                    }
                    // Cohérence : les slots refusés doivent former la FIN de la liste. Un refus suivi d'un
                    // slot accepté est suspect (refus passager) → ces slots sont relus à la prochaine tentative.
                    int dernierAccepte = -1;
                    for (int i = 0; i < NB_SLOTS; i++) if (recus[i] != null && !refuses[i]) dernierAccepte = i;
                    for (int i = 0; i < dernierAccepte; i++) {
                        if (refuses[i]) {
                            recus[i] = null;
                            refuses[i] = false;
                            derniereErreur[i] = "sélection refusée alors qu'un slot suivant est configuré (refus passager?)";
                        }
                    }
                    boolean tousRecus = true;
                    for (int i = 0; i < NB_SLOTS; i++) if (recus[i] == null) { tousRecus = false; break; }
                    if (tousRecus) break;
                }
            } finally {
                // 4. Toujours remettre le produit courant d'origine (3 essais).
                boolean restaure = false;
                Exception errRestore = null;
                for (int t = 1; t <= MAX_TENTATIVES && !restaure; t++) {
                    try { lien.opSetField(0, new byte[]{(byte) idxOrigine}); restaure = true; }
                    catch (Exception e) { errRestore = e; }
                }
                if (!restaure) {
                    com.pa.lcr.lcp.log.LogBus.err(node, "Validation.produits",
                        new java.io.IOException("serial=" + serial + " — IMPOSSIBLE de remettre le produit courant (#0) à "
                            + idxOrigine + " après " + MAX_TENTATIVES + " tentatives: "
                            + (errRestore != null ? errRestore.getMessage() : "?")));
                }
            }

            if (annule) {
                com.pa.lcr.lcp.log.LogBus.api(node, TAG + " serial=" + serial + " — annulé par l'utilisateur, rien enregistré");
                return "\n  produits: ⛔ scan annulé — rien enregistré";
            }

            // 5. Verdict : 16/16 → on enregistre ; sinon rien + erreur Support.
            java.util.List<com.pa.lcr.lcp.LcpLink.ProductScanResult> liste = new java.util.ArrayList<>();
            StringBuilder manquants = new StringBuilder();
            for (int i = 0; i < NB_SLOTS; i++) {
                if (recus[i] != null) {
                    com.pa.lcr.lcp.LcpLink.ProductScanResult r = recus[i];
                    // Slot sans description NI code = vide : rien à inscrire (le type seul, ex. 7 "Aucun", ne compte pas).
                    if (r.description.isEmpty() && r.productCode.isEmpty() && r.productType != -1)
                        r = new com.pa.lcr.lcp.LcpLink.ProductScanResult(r.noteIdx, "", "", -1);
                    liste.add(r);
                    continue;
                }
                if (manquants.length() > 0) manquants.append("; ");
                manquants.append("slot ").append(i + 1).append(" (").append(derniereErreur[i]).append(")");
            }
            if (manquants.length() > 0) {
                com.pa.lcr.lcp.log.LogBus.err(node, "Validation.produits",
                    new java.io.IOException("serial=" + serial + " — produits INCOMPLETS (" + liste.size()
                        + "/" + NB_SLOTS + ") après " + MAX_TENTATIVES + " tentatives, rien enregistré: " + manquants));
                return "\n  produits: ⚠ incomplets (" + liste.size() + "/" + NB_SLOTS
                    + " reçus) — rien enregistré (voir log Support)";
            }
            com.pa.lcr.lcp.storage.RegisterProductStore store =
                new com.pa.lcr.lcp.storage.RegisterProductStore(getApplicationContext());
            int modifies;
            try { modifies = store.upsertDepuisValidation(serial, node, liste); }
            finally { store.close(); }
            if (modifies < 0) {
                return "\n  produits: ⚠ 16/16 reçus mais enregistrement local en échec (voir log Support)";
            }
            int nonVides = 0;
            for (com.pa.lcr.lcp.LcpLink.ProductScanResult r : liste)
                if (!r.description.isEmpty() || !r.productCode.isEmpty()) nonVides++;
            serialsProduitsValides.add(serial);
            com.pa.lcr.lcp.log.LogBus.api(node, TAG + " serial=" + serial + " — 16/16 reçus, " + nonVides
                + " non vide(s), " + modifies + " créé(s)/modifié(s)");
            return "\n  produits: ✅ 16/16 reçus — " + nonVides + " non vide(s), " + modifies + " créé(s)/modifié(s)";
        } catch (Exception e) {
            try { com.pa.lcr.lcp.log.LogBus.err(node, "Validation.produits", e); } catch (Exception ignored) {}
            return "\n  produits: ⚠ erreur inattendue (voir log Support)";
        }
    }

    private String decodeSerialBytes(byte[] raw) {
        if (raw == null || raw.length == 0) return null;
        String s = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
        int nul = s.indexOf('\0');
        if (nul >= 0) s = s.substring(0, nul);
        s = s.trim();
        return s.isEmpty() ? null : s;
    }

    private void btConnectSelected() {
        // ✅ FIX (7 août 2026, demande Paul — coupe-circuit) — un vrai clic
        // manuel sur Connexion depuis Configure réarme le coupe-circuit —
        // l'utilisateur a explicitement repris le contrôle, la reconnexion
        // automatique peut recommencer à fonctionner normalement.
        if (autoReconnectCircuitBroken) {
            autoReconnectCircuitBroken = false;
            autoReconnectStreakCount = 0;
            logUi(null, "Coupe-circuit réarmé (action manuelle depuis Configure)");
        }
        if (!ensureBtConnectPermission()) {
            if (txtBtStatus != null) txtBtStatus.setText("BT : permission requise (BLUETOOTH_CONNECT)");
            logMedia1("BT Connect: permission");
            return;
        }

        final BluetoothDevice dev = getSelectedBonded();
        if (dev == null) {
            if (txtBtStatus != null) txtBtStatus.setText("BT : aucun device sélectionné");
            logMedia1("BT Connect: aucun device");
            return;
        }

        logMedia1("BT Connect: demandé " + dev.getAddress());

        if (txtBtStatus != null) txtBtStatus.setText("BT : connecting…");

        // ✅ FIX (13 août 2026, même raison que DeepLinkHandler.safeExecute —
        // voir ce fichier) — protection identique par cohérence, même si le
        // risque est plus faible ici (pas d'attente réseau entre le clic et
        // cet appel).
        try {
            btExec.execute(() -> {
            BluetoothSocket s = null;
            try {
                btDisconnect();

                // ✅ FIX: éviter que la discovery casse le RFCOMM (ret=-1)
                try { if (btAdapter != null) btAdapter.cancelDiscovery(); } catch (Exception ignored) {}

                // ✅ FIX: insecure RFCOMM d'abord (souvent requis sur adaptateurs série),
                // puis fallback secure si nécessaire.
                try {
                    s = dev.createInsecureRfcommSocketToServiceRecord(SPP_UUID);
                } catch (Exception insecureNotSupported) {
                    s = dev.createRfcommSocketToServiceRecord(SPP_UUID);
                }

                s.connect();

                btSocket = s;
                btIn = s.getInputStream();
                btOut = s.getOutputStream();

                // ✅ Option A: publish BT connected
                try {
                    lastBtMac = (dev != null ? dev.getAddress() : null);
                    if (mediaTransportManager != null) {
                        mediaTransportManager.onBtConnected(dev, btSocket, btIn, btOut, "BT SPP CONNECTED");
                    }
                    // ✅ CONFIGURE: média activé -> rebind tab sur BT
                    try { onConfigureMediaActivated(MediaTransportManager.btKey(lastBtMac), "BT_READY"); } catch (Exception ignored) {}
                } catch (Exception ignored) {}
                ui.postDelayed(this::refreshAllTabsMediaStatus, 200);
                if (mediaProfileStore != null) {
                    mediaProfileStore.setActiveBt(dev.getName(), dev.getAddress(), SPP_UUID.toString());
                    mediaProfileStore.setActiveStatus("CONNECTED", null);
                }
                ui.post(() -> {
                    if (txtBtStatus != null) txtBtStatus.setText("BT : CONNECTED — " + dev.getName());
                    updateMediaStatusUi();
                });
                logMedia1("BT Connect: OK " + dev.getAddress());

            } catch (Exception e) {

                try { if (s != null) s.close(); } catch (Exception ignored) {}

                // ✅ Option A: publish BT error
                try {
                    String mac = (dev != null ? dev.getAddress() : lastBtMac);
                    if (mediaTransportManager != null) {
                        mediaTransportManager.onBtError(mac,
                                (e.getMessage() != null) ? e.getMessage() : e.getClass().getSimpleName());
                    }
                } catch (Exception ignored) {}

                if (mediaProfileStore != null) {
                    mediaProfileStore.setActiveBt(dev.getName(), dev.getAddress(), SPP_UUID.toString());
                    mediaProfileStore.setActiveStatus("ERROR",
                            (e.getMessage() != null) ? e.getMessage() : e.getClass().getSimpleName());
                }

                ui.post(() -> {
                    if (txtBtStatus != null) txtBtStatus.setText("BT : FAIL — " +
                            (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
                    updateMediaStatusUi();
                });

                logMedia1("BT Connect: ÉCHEC " + dev.getAddress());
            }
        });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            android.util.Log.w("MainActivity", "connectBt: btExec déjà fermé — tâche abandonnée proprement");
        }
    }

    public synchronized void btDisconnect() {
        logMedia1("BT Disconnect: " + (lastBtMac != null ? lastBtMac : "-"));

        // ✅ Option A: publish BT disconnected
        try {
            if (mediaTransportManager != null) {
                mediaTransportManager.onBtDisconnected(lastBtMac, "BT disconnected");
            }
        } catch (Exception ignored) {}

        try { if (btIn != null) btIn.close(); } catch (Exception ignored) {}
        try { if (btOut != null) btOut.close(); } catch (Exception ignored) {}
        try { if (btSocket != null) btSocket.close(); } catch (Exception ignored) {}

        btIn = null;
        btOut = null;
        btSocket = null;

        if (mediaProfileStore != null) {
            try { mediaProfileStore.setActiveStatus("DISCONNECTED", null); } catch (Exception ignored) {}
        }

        final String disconnectedMac = lastBtMac;
        lastBtMac = null;

        ui.post(() -> {
            if (txtBtStatus != null) txtBtStatus.setText("BT : DISCONNECTED");
            updateMediaStatusUi();
            // Forcer à (OFF) seulement les tabs du BT déconnecté
            // ✅ FIX (6 août 2026, concurrence) — même si ce bloc tourne sur
            // le thread UI, d'autres threads peuvent muter tabsByKey en
            // parallèle pendant cette itération.
            try {
                String disconnectedKey = disconnectedMac != null
                    ? MediaTransportManager.btKey(disconnectedMac) : null;
                synchronized (tabsByKey) {
                    for (TabSpec s : tabsByKey.values()) {
                        if (s == null) continue;
                        if (disconnectedKey != null
                                && !disconnectedKey.equalsIgnoreCase(s.transportKey)) continue;
                        String ms = mediaShortFromTransportKey(s.transportKey);
                        if ("BT".equalsIgnoreCase(ms)) {
                            updateRegisterTabLabel(s.tabKey,
                                tabLabelOf(ms + "(OFF)", s.node, s.serialId, s.isLc3)
                                + (s.qtySuffix != null ? s.qtySuffix : ""));
                        }
                    }
                }

            } catch (Exception ignored) {}
        });

        logMedia1("BT Disconnect: OK");
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        
	if (requestCode == REQ_STORAGE_LEGACY) {
		boolean ok = (grantResults != null && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED);
		if (ok) {
			toast("Storage OK (Android 9): accès Downloads accordé");
			logUi(null, "Storage permission granted (Downloads)");
		} else {
			toast("Storage refusé: /Download indisponible (Android 9)");
			logUi(null, "Storage permission denied (Downloads)");
		}
		return;
	}
        if (requestCode == REQ_LOCATION_BT_SIGNAL) {
            boolean ok = (grantResults != null && grantResults.length > 0);
            if (ok) for (int gr : grantResults) if (gr != PackageManager.PERMISSION_GRANTED) { ok = false; break; }
            if (ok) logMedia1("BT Signal: permission localisation accordée");
            else { logMedia1("BT Signal: permission localisation refusée"); toast("Permission localisation requise pour le scan RSSI BT"); }
            return;
        }

if (requestCode == 9101) {
            boolean ok = (grantResults != null && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED);
            if (ok) refreshBondedBtList();
            else if (txtBtStatus != null) txtBtStatus.setText("BT : permission refusée");
            if (!ok) logMedia1("BT Permission: refusée");
        }
    }

    /**
     * ✅ Permission localisation requise pour BluetoothAdapter.startDiscovery() (scan RSSI).
     * Android 6-11 : ACCESS_FINE_LOCATION
     * Android 12+  : BLUETOOTH_SCAN
     */
    private boolean ensureLocationPermissionForBtScan(boolean prompt) {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // ✅ 19 nov 2026 (demande Paul — « je veux la qualité du signal ») : BLUETOOTH_SCAN est déclarée SANS
                // neverForLocation → Android 12+ exige AUSSI la localisation pour que la découverte livre des résultats.
                boolean scanOk = ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED;
                boolean locOk = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
                if (scanOk && locOk) return true;
                if (!prompt) return false;
                java.util.List<String> manque = new java.util.ArrayList<>();
                if (!scanOk) manque.add(Manifest.permission.BLUETOOTH_SCAN);
                if (!locOk) manque.add(Manifest.permission.ACCESS_FINE_LOCATION);
                ActivityCompat.requestPermissions(this, manque.toArray(new String[0]), REQ_LOCATION_BT_SIGNAL);
                return false;
            }
            int p = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION);
            if (p == PackageManager.PERMISSION_GRANTED) return true;
            if (!prompt) return false;
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_LOCATION_BT_SIGNAL);
            return false;
        } catch (Exception ignored) { return false; }
    }

// =========================
// CONFIGURE: Ajout manuel (2 registres par média)
// - Node saisi -> Connect -> lecture #80 (serial) -> mise à jour slot + upsert tab
// - Persisté en SharedPreferences (simple)
// =========================
private static final String PREF_USB_NODE1 = "manual_usb_node1";
private static final String PREF_USB_NODE2 = "manual_usb_node2";
private static final String PREF_USB_SER1  = "manual_usb_ser1";
private static final String PREF_USB_SER2  = "manual_usb_ser2";
private static final String PREF_BT_NODE1  = "manual_bt_node1";
private static final String PREF_BT_NODE2  = "manual_bt_node2";
private static final String PREF_BT_SER1   = "manual_bt_ser1";
private static final String PREF_BT_SER2   = "manual_bt_ser2";

private void loadManualSlotsFromPrefs() {
    try {
        SharedPreferences p = getSharedPreferences("prefs", MODE_PRIVATE);

        int un1 = p.getInt(PREF_USB_NODE1, 0);
        int un2 = p.getInt(PREF_USB_NODE2, 0);
        String us1 = p.getString(PREF_USB_SER1, "");
        String us2 = p.getString(PREF_USB_SER2, "");

        int bn1 = p.getInt(PREF_BT_NODE1, 0);
        int bn2 = p.getInt(PREF_BT_NODE2, 0);
        String bs1 = p.getString(PREF_BT_SER1, "");
        String bs2 = p.getString(PREF_BT_SER2, "");

        if (edtUsbNode1 != null && un1 > 0) edtUsbNode1.setText(String.valueOf(un1));
        if (edtUsbNode2 != null && un2 > 0) edtUsbNode2.setText(String.valueOf(un2));
        if (txtUsbSerial1 != null) txtUsbSerial1.setText("#Série : " + ((us1 == null || us1.trim().isEmpty()) ? "—" : us1));
        if (txtUsbSerial2 != null) txtUsbSerial2.setText("#Série : " + ((us2 == null || us2.trim().isEmpty()) ? "—" : us2));

        if (edtBtNode1 != null && bn1 > 0) edtBtNode1.setText(String.valueOf(bn1));
        if (edtBtNode2 != null && bn2 > 0) edtBtNode2.setText(String.valueOf(bn2));
        if (txtBtSerial1 != null) txtBtSerial1.setText("#Série : " + ((bs1 == null || bs1.trim().isEmpty()) ? "—" : bs1));
        if (txtBtSerial2 != null) txtBtSerial2.setText("#Série : " + ((bs2 == null || bs2.trim().isEmpty()) ? "—" : bs2));

    } catch (Exception ignored) {}
}

private void saveManualSlotToPrefs(boolean usb, int slot, int node, String serial) {
    try {
        SharedPreferences p = getSharedPreferences("prefs", MODE_PRIVATE);
        SharedPreferences.Editor e = p.edit();
        if (usb) {
            if (slot == 1) { e.putInt(PREF_USB_NODE1, node); e.putString(PREF_USB_SER1, serial != null ? serial : ""); }
            if (slot == 2) { e.putInt(PREF_USB_NODE2, node); e.putString(PREF_USB_SER2, serial != null ? serial : ""); }
        } else {
            if (slot == 1) { e.putInt(PREF_BT_NODE1, node); e.putString(PREF_BT_SER1, serial != null ? serial : ""); }
            if (slot == 2) { e.putInt(PREF_BT_NODE2, node); e.putString(PREF_BT_SER2, serial != null ? serial : ""); }
        }
        e.apply();
    } catch (Exception ignored) {}
}

private int readNode(EditText edt) {
    try {
        if (edt == null) return -1;
        String s = String.valueOf(edt.getText());
        if (s == null) return -1;
        s = s.trim();
        if (s.isEmpty()) return -1;
        int n = Integer.parseInt(s);
        if (n < 1 || n > 250) return -1;
        return n;
    } catch (Exception ignored) { return -1; }
}

private void connectManualUsbSlot(int slot) {
    int node = (slot == 1) ? readNode(edtUsbNode1) : readNode(edtUsbNode2);
    if (node < 0) { toast("USB: node invalide (1..250)"); return; }

    TransportIo io = null;
    try {
        if (mediaTransportManager != null) io = mediaTransportManager.getByKey(MediaTransportManager.KEY_USB);
    } catch (Exception ignored) {}

    if (io == null || !io.isOpen()) {
        toast("USB(OFF): média non prêt");
        if (slot == 1 && txtUsbSerial1 != null) txtUsbSerial1.setText("#Série : USB(OFF)");
        if (slot == 2 && txtUsbSerial2 != null) txtUsbSerial2.setText("#Série : USB(OFF)");
        return;
    }

    TextView out = (slot == 1) ? txtUsbSerial1 : txtUsbSerial2;
    ensureActiveTransport(io.getKey(), "MANUAL_USB");
 connectManualWithIo(io, io.getKey(), "USB", slot, node, out, true);
}

private void connectManualBtSlot(int slot) {
    int node = (slot == 1) ? readNode(edtBtNode1) : readNode(edtBtNode2);
    if (node < 0) { toast("BT: node invalide (1..250)"); return; }

    // ✅ BT manuel: ne dépend pas de lastBtMac. Cherche un BT READY.
    TransportIo io = null;
    String transportKey = null;
    try {
        if (mediaTransportManager != null) {
            java.util.List<TransportSnapshot> snaps = mediaTransportManager.listSnapshots();
            if (snaps != null) {
                for (TransportSnapshot s : snaps) {
                    if (s == null || s.key == null) continue;
                    if (!s.key.toUpperCase(java.util.Locale.ROOT).startsWith("BT:")) continue;
                    if (s.status != TransportStatus.READY) continue;
                    transportKey = s.key;
                    io = mediaTransportManager.getByKey(s.key);
                    if (io != null && io.isOpen()) break;
                }
            }
        }
    } catch (Exception ignored) {}

    // fallback: si lastBtMac présent
    if ((io == null || !io.isOpen()) && lastBtMac != null && !lastBtMac.trim().isEmpty()) {
        try {
            transportKey = MediaTransportManager.btKey(lastBtMac);
            if (mediaTransportManager != null) io = mediaTransportManager.getByKey(transportKey);
        } catch (Exception ignored) {}
    }

    if (io == null || !io.isOpen()) {
        toast("BT(OFF): média non prêt");
        if (slot == 1 && txtBtSerial1 != null) txtBtSerial1.setText("#Série : BT(OFF)");
        if (slot == 2 && txtBtSerial2 != null) txtBtSerial2.setText("#Série : BT(OFF)");
        return;
    }

    TextView out = (slot == 1) ? txtBtSerial1 : txtBtSerial2;
    ensureActiveTransport((transportKey != null ? transportKey : io.getKey()), "MANUAL_BT");
 connectManualWithIo(io, (transportKey != null ? transportKey : io.getKey()), "BT", slot, node, out, false);
}

private void connectManualWithIo(TransportIo io, String transportKey, String mediaShort, int slot, int node, TextView out, boolean usb) {
    if (io == null || !io.isOpen()) return;
    final int from = 255;

    scanExec.execute(() -> {
        try {
            LcpLink tmp = new LcpLink(io, node, from, true);
            byte[] b80 = tmp.opGetField(80, 600);
            String serial = decodeAz(b80);
            if (serial == null) serial = "";
            serial = serial.trim();

            final String fSerial = serial;
            ui.post(() -> {
                if (out != null) out.setText("#Série : " + (fSerial.isEmpty() ? "—" : fSerial));
            });

            if (fSerial.isEmpty()) {
                ui.post(() -> toast(mediaShort + ": lecture #80 (serial) échouée"));
                saveManualSlotToPrefs(usb, slot, node, "");
                return;
            }

            final String tk = transportKey;
            ui.post(() -> {
                upsertRegisterTabFromScan(tk, node, from, fSerial, true);
                refreshAllTabsMediaStatus();
            });

            saveManualSlotToPrefs(usb, slot, node, fSerial);

        } catch (Exception e) {
            ui.post(() -> toast(mediaShort + ": connect manuel ERR: " + safeMsg(e)));
        }
    });
}



 // =========================
 // ✅ Reçu des tabs: média OFF/not-ready (pour que l'API/FS sache avant/pendant)
 // =========================
 public void reportMediaNotReadyFromTab(int node, String serialId, String transportKey, String origin, String detail) {
     try {
         String media = mediaShortFromTransportKey(transportKey);
         LogBus.api(node, "TAB_MEDIA_STATUS OFF (from TAB) media=" + media + " origin=" + origin + " detail=" + detail);

         if (deliveryStore == null) return;
         String serial = safeSerial(serialId);
         if (serial.isEmpty()) serial = "__TAB__";
         String ticketKey = "TAB-" + (node & 0xFF);

         JSONObject data = new JSONObject();
         data.put("event_type", "TAB_MEDIA_STATUS");
         data.put("state", "OFF");
         data.put("media", media);
         data.put("transport_key", transportKey);
         data.put("node", (node & 0xFF));
         data.put("serial_id", serial);
         data.put("origin", origin != null ? origin : "-");
         data.put("detail", detail != null ? detail : "-");
         data.put("ts_ms", System.currentTimeMillis());

         deliveryStore.upsertSummaryAsync(serial, ticketKey, null, "TAB_OFF", DeliveryLogStore.SOURCE_UI, null, null, null);
         deliveryStore.openAttemptAsync(serial, ticketKey, DeliveryLogStore.SOURCE_UI, null, attemptId -> {
             deliveryStore.addEventAsync(attemptId, DeliveryLogStore.LEVEL_INFO,
                     "TAB_MEDIA_STATUS",
                     "Tab media OFF (reported)",
                     data.toString());
             deliveryStore.closeAttemptAsync(attemptId, "DONE", data.toString(), null);
         });
     } catch (Exception ignored) {}
 }



    // =========================
    // ✅ B1 FSM: rendre un transport ACTIVE avant toute opération IO (USB/BT)
    // =========================
    

    // =========================
    // ✅ Guard switch média (CONFIGURE)
    // - Empêche les probes/validations pendant un switch (BT↔USB)
    // - Rebind le tab courant sur le nouveau transport (évite "Transport not open")
    // =========================
    private void beginMediaSwitchGuard(String reason) {
        try {
            long now = System.currentTimeMillis();
            mediaSwitchGuardUntilMs = now + 800; // 0.8s
            logMedia1("MEDIA SWITCH (guard) " + (reason != null ? reason : ""));
        } catch (Exception ignored) {}
    }

    private boolean isMediaSwitchGuardActive() {
        try { return System.currentTimeMillis() < mediaSwitchGuardUntilMs; }
        catch (Exception e) { return false; }
    }

    /**
     * Appelé quand un média devient READY via CONFIGURE (USB Open/Ping / BT Connect).
     * But: forcer le transport actif + rebind sur un tab du même registre.
     */
    public void onConfigureMediaActivated(String transportKey, String reason) {
        if (transportKey == null || transportKey.trim().isEmpty()) return;
        beginMediaSwitchGuard(reason);
        final String tk = transportKey.trim();

        // 1) activer exclusif immédiatement
        ensureActiveTransport(tk, "CONFIGURE_MEDIA_SWITCH");

        // ✅ FIX (perf) : si un onglet valide existe DÉJÀ pour ce transport
        // précis, on réutilise directement son node/serial/isLc3 connus —
        // aucune sonde réseau nécessaire. Avant ce correctif, CHAQUE arrivée
        // de deep link relançait une sonde réelle (jusqu'à ~600ms+ sur TCP)
        // au node=250 codé en dur, alors que le vrai node peut être différent
        // (ex: LC3 au node 245) — la sonde échouait donc systématiquement
        // pour rien, ajoutant un délai perceptible sans aucun bénéfice.
        //
        // ✅ FIX (6 août 2026, demande Paul — "je ne veux en aucun cas
        // courcircuiter la recherche d'un registre... en arrivant de
        // deeplink ou en branchant usb ou bt") — ce chemin sautait la sonde
        // ENTIÈREMENT sur la seule base qu'un tab existait déjà, sans
        // jamais vérifier que le transport était réellement encore ouvert —
        // un vrai court-circuit de la recherche, exactement ce qui est
        // interdit maintenant. Corrigé : on vérifie toujours l'état RÉEL du
        // transport (io.isOpen()) avant de réutiliser le node/serial en
        // cache — seule la sonde LENTE (identification node/serial) est
        // évitée quand elle est déjà connue, jamais la vérification de base
        // que la connexion existe vraiment. Si le transport n'est pas
        // réellement ouvert, on tombe dans la recherche complète ci-dessous
        // — jamais de court-circuit silencieux.
        try {
            java.util.List<TabSpec> tabSnapshot;
            synchronized (tabsByKey) { tabSnapshot = new ArrayList<>(tabsByKey.values()); }
            for (TabSpec spec : tabSnapshot) {
                if (spec != null && tk.equalsIgnoreCase(spec.transportKey)
                        && spec.serialId != null && !spec.serialId.trim().isEmpty()) {
                    com.pa.lcr.lcp.transport.TransportIo ioCheck =
                        (mediaTransportManager != null) ? mediaTransportManager.getByKey(tk) : null;
                    boolean reallyOpen = false;
                    try { reallyOpen = (ioCheck != null && ioCheck.isOpen()); } catch (Exception ignored2) {}
                    if (!reallyOpen) {
                        android.util.Log.i("MainActivity", "onConfigureMediaActivated: onglet connu pour " + tk
                            + " mais transport réellement fermé — pas de court-circuit, recherche complète");
                        break; // sort de la boucle, continue vers la recherche complète plus bas
                    }
                    final int knownNode = spec.node;
                    final String knownSerial = spec.serialId;
                    final boolean knownIsLc3 = spec.isLc3;
                    android.util.Log.i("MainActivity", "onConfigureMediaActivated: onglet déjà connu pour " + tk
                            + " (node=" + knownNode + " serial=" + knownSerial + "), transport réellement ouvert — sonde d'identification évitée");
                    ui.post(() -> {
                        try {
                            // ✅ CORRIGÉ (28 août 2026, demande Paul —
                            // "pourquoi n'es-tu pas capable de laisser
                            // tranquille la section produit et preset") —
                            // trouvé un DEUXIÈME chemin, jamais couvert par
                            // le correctif du 27 août (celui-là ne visait
                            // que l'appel direct dans DeepLinkHandler.
                            // lancerLivraison). Ce chemin-ci force
                            // focus=true INCONDITIONNELLEMENT, alors qu'on
                            // est précisément dans la branche "onglet déjà
                            // connu... transport réellement ouvert" — la
                            // même situation que le correctif du 27 août
                            // visait à protéger. focus=true déclenche
                            // showRegisterFragmentByKey() → onTabActivated()
                            // → runInitSequence() AU COMPLET (PRODUIT/
                            // COMPARAISON_TICKET/PRESET/...), à chaque fois
                            // que ce chemin s'exécute — jusqu'ici protégé
                            // seulement par coïncidence de timing (le
                            // anti-rebond 200ms de upsertRegisterTabFromScan
                            // attrapait ce doublon presque toujours, mais
                            // pas par conception). Un tab déjà connu et
                            // déjà ouvert n'a besoin d'aucune réactivation.
                            upsertRegisterTabFromScan(tk, knownNode, 255, knownSerial, false, knownIsLc3);
                            refreshAllTabsMediaStatus();
                        } catch (Exception ignored) {}
                    });
                    return;
                }
            }
        } catch (Exception ignored) {}

        // ✅ FIX : ne JAMAIS présumer que l'onglet actuellement affiché
        // (currentTabKey) appartient au transport qu'on vient d'activer.
        // Avant ce correctif, le node+serial de l'onglet courant étaient
        // réutilisés aveuglément pour N'IMPORTE QUEL nouveau transport
        // activé (ex: scan BT alors qu'un LC3 était affiché en TCP) — la
        // logique de "migration" d'upsertRegisterTabFromScan supprimait
        // alors l'onglet existant en le croyant "déplacé" vers le nouveau
        // média, alors qu'il s'agit de deux registres réellement
        // indépendants pouvant coexister connectés simultanément.
        //
        // Seule une VRAIE sonde sur CE transport peut justifier de créer
        // ou migrer un onglet — jamais une simple supposition basée sur
        // "quel onglet est affiché à l'écran". Ce chemin ne s'exécute
        // maintenant que pour un transport VRAIMENT nouveau (aucun onglet
        // existant trouvé ci-dessus).
        int node = 250; // valeur neutre, uniquement pour tenter la sonde ci-dessous
        String serial = null;
        try {
            TransportIo ioT = (mediaTransportManager != null) ? mediaTransportManager.getByKey(tk) : null;
            if (ioT != null && ioT.isOpen()) {
                // ✅ FIX CRITIQUE (11 août 2026, demande Paul — "on est
                // revenu avec timeout verrou, cherche encore") — trouvé en
                // retraçant l'horodatage exact d'un vrai incident : cette
                // sonde crée un DEUXIÈME LcpLink indépendant, directement
                // sur le MÊME transport physique qu'une vraie session
                // active utilise déjà — complètement en dehors du verrou
                // partagé (LcpNodeLocks). Deux instances LcpLink écrivant/
                // lisant sur le même socket sans coordination = collision
                // au niveau du flux physique — exactement le même
                // phénomène documenté le 25 juin (jamais fermé pour ce
                // chemin précis). La vraie session, elle, attend
                // correctement son tour via le verrou, mais n'obtient
                // jamais de réponse cohérente puisque cette sonde
                // désynchronise le flux en parallèle. Corrigé : si une
                // vraie session existe déjà pour ce node sur CE transport,
                // on réutilise directement son identité connue au lieu de
                // sonder à nouveau avec un LcpLink concurrent — la sonde
                // brute ne sert que quand AUCUNE session n'existe encore.
                boolean sessionDejaActive = false;
                try {
                    RegisterSessionManager smCheck = RegisterSessionManager.get(this);
                    DeliveryController dcExistant = smCheck.getController(tk, node);
                    if (dcExistant != null && !dcExistant.isStopped()) {
                        sessionDejaActive = true;
                        android.util.Log.i("MainActivity", "onConfigureMediaActivated: session déjà active "
                            + "pour " + tk + " node=" + node + " — sonde brute évitée (pas de LcpLink concurrent)");
                    }
                } catch (Exception ignored) {}
                if (sessionDejaActive) {
                    // ✅ CORRIGÉ (24 août 2026, demande Paul — "je suis
                    // obligé de débrancher et rebrancher le câble... pour
                    // voir le tab avec toutes les informations") — trouvé :
                    // ce chemin supposait que "la gestion du tab est déjà
                    // couverte ailleurs" et se contentait de rafraîchir le
                    // statut sans JAMAIS afficher le tab — une supposition
                    // qui ne tient pas toujours (ex: session créée mais
                    // tab jamais montré à cause d'un focus=false ailleurs).
                    // Corrigé : cherche un spec connu pour ce transport
                    // (même pattern que la recherche en haut de cette
                    // méthode) et force l'affichage si trouvé, au lieu de
                    // supposer que c'est déjà fait.
                    try {
                        java.util.List<TabSpec> snap2;
                        synchronized (tabsByKey) { snap2 = new ArrayList<>(tabsByKey.values()); }
                        for (TabSpec spec2 : snap2) {
                            if (spec2 != null && tk.equalsIgnoreCase(spec2.transportKey)
                                    && spec2.serialId != null && !spec2.serialId.trim().isEmpty()) {
                                final int kNode = spec2.node;
                                final String kSerial = spec2.serialId;
                                final boolean kLc3 = spec2.isLc3;
                                android.util.Log.i("MainActivity", "onConfigureMediaActivated: session déjà active "
                                    + "ET spec connu pour " + tk + " — affichage forcé du tab (correctif débranchement/rebranchement)");
                                ui.post(() -> {
                                    try {
                                        upsertRegisterTabFromScan(tk, kNode, 255, kSerial, true, kLc3);
                                        refreshAllTabsMediaStatus();
                                    } catch (Exception ignored) {}
                                });
                                return;
                            }
                        }
                    } catch (Exception ignored) {}
                    // Une vraie session existe déjà sur ce transport — rien de
                    // plus à faire ici (la gestion du tab pour cette session
                    // est déjà couverte ailleurs). Juste rafraîchir l'affichage,
                    // jamais créer de LcpLink concurrent sur ce transport.
                    ui.post(this::refreshAllTabsMediaStatus);
                    return;
                }
                ProbeResult pr = probeRegisterReadable(ioT, node, 255, null);
                if (pr != null && pr.ok && pr.serial != null && isPlausibleSerial(pr.serial)) {
                    serial = safeSerial(pr.serial);
                }
            }
        } catch (Exception ignored) {}

        if (serial == null || serial.trim().isEmpty() || !isPlausibleSerial(serial)) {
            // Rien de réel trouvé sur ce transport — ne touche à AUCUN onglet existant.
            ui.post(this::refreshAllTabsMediaStatus);
            return;
        }

        final int fNode = node;
        final String fSerial = serial;

        // 2) créer/activer un tab pour ce transport (registre réellement sondé) + focus
        ui.post(() -> {
            try {
                upsertRegisterTabFromScan(tk, fNode, 255, fSerial, true);
                refreshAllTabsMediaStatus();
            } catch (Exception ignored) {}
        });
    }


    // =========================
    // ✅ Status(B) -> TAB label Net/Gross
    // - SUCCÈS: afficher N/G sur le tab
    // - ÉCHEC : effacer N/G du tab
    // =========================
    public void reportTabQuantitiesFromStatusB(int node, String serialId, String transportKey, double net, double gross) {
        try {
            String serial = safeSerial(serialId);
            TabSpec spec = null;

            // 1) match exact (media,node,serial)
            if (!serial.isEmpty()) {
                String media = mediaShortFromTransportKey(transportKey);
                String key = tabKeyOf(media, node, serial);
                spec = tabsByKey.get(key);
            }

            // ✅ FIX (6 août 2026, concurrence) — les 3 boucles ci-dessous
            // protégées.
            // 2) fallback (node,serial)
            if (spec == null && !serial.isEmpty()) {
                synchronized (tabsByKey) {
                    for (TabSpec s : tabsByKey.values()) {
                        if (s == null) continue;
                        if ((s.node & 0xFF) != (node & 0xFF)) continue;
                        if (!serial.equalsIgnoreCase(safeSerial(s.serialId))) continue;
                        spec = s;
                        break;
                    }
                }
            }

            // 3) fallback (node,transportKey)
            if (spec == null) {
                String tk = (transportKey != null ? transportKey.trim() : "");
                if (!tk.isEmpty()) {
                    synchronized (tabsByKey) {
                        for (TabSpec s : tabsByKey.values()) {
                            if (s == null) continue;
                            if ((s.node & 0xFF) != (node & 0xFF)) continue;
                            String stk = (s.transportKey != null ? s.transportKey.trim() : "");
                            if (tk.equalsIgnoreCase(stk)) {
                                spec = s;
                                break;
                            }
                        }
                    }
                }
            }

            if (spec == null) return;
            spec.qtySuffix = formatQtyLabel(net, gross);
            String base = tabLabelOf(spec.mediaShort, spec.node, spec.serialId, spec.isLc3);
            updateRegisterTabLabel(spec.tabKey, base + spec.qtySuffix);
        } catch (Exception ignored) {}
    }

    public void clearTabQuantitiesFromStatusB(int node, String serialId, String transportKey) {
        try {
            String serial = safeSerial(serialId);
            TabSpec spec = null;

            if (!serial.isEmpty()) {
                String media = mediaShortFromTransportKey(transportKey);
                String key = tabKeyOf(media, node, serial);
                spec = tabsByKey.get(key);
            }

            // ✅ FIX (6 août 2026, concurrence)
            if (spec == null && !serial.isEmpty()) {
                synchronized (tabsByKey) {
                    for (TabSpec s : tabsByKey.values()) {
                        if (s == null) continue;
                        if ((s.node & 0xFF) != (node & 0xFF)) continue;
                        if (!serial.equalsIgnoreCase(safeSerial(s.serialId))) continue;
                        spec = s;
                        break;
                    }
                }
            }

            if (spec == null) {
                String tk = (transportKey != null ? transportKey.trim() : "");
                if (!tk.isEmpty()) {
                    synchronized (tabsByKey) {
                        for (TabSpec s : tabsByKey.values()) {
                            if (s == null) continue;
                            if ((s.node & 0xFF) != (node & 0xFF)) continue;
                            String stk = (s.transportKey != null ? s.transportKey.trim() : "");
                            if (tk.equalsIgnoreCase(stk)) { spec = s; break; }
                        }
                    }
                }
            }

            if (spec == null) return;
            spec.qtySuffix = null;
            String base = tabLabelOf(spec.mediaShort, spec.node, spec.serialId, spec.isLc3);
            updateRegisterTabLabel(spec.tabKey, base);
        } catch (Exception ignored) {}
    }

// =========================================================
// ✅ AJOUTÉ (17 nov 2026, demande Paul — "il faut trouver les registres sur le 250 par défaut, si pas trouvé selon les
// BT il faut demander de chercher les registres") — jamais lancé tout seul : une boîte de dialogue PROPOSE de chercher
// sur tous les nodes. Rien n'est proposé pendant une livraison, un diagnostic, une connexion auto en cours, ni plus
// d'une fois toutes les 5 minutes (un refus n'est pas redemandé en boucle). Le scan lui-même est celui des boutons
// Scan BT/USB de Configure (scanRegistersWithIo), qui crée les tabs avec le VRAI node et le VRAI #série.
// =========================================================
private volatile boolean rechercheDialogOuvert = false;
private volatile long rechercheDernierePropositionMs = 0L;
private static final long RECHERCHE_REPROPOSITION_MS = 5 * 60 * 1000L;

private final com.pa.lcr.lcp.MultiRegisterApiFacadeImpl.RechercheSuggereeListener rechercheSuggereeListener =
    keys -> runOnUiThread(() -> proposerRechercheRegistres(keys));

private void proposerRechercheRegistres(java.util.List<String> transportKeysEssayes) {
    try {
        if (isFinishing() || isDestroyed()) return;
        if (rechercheDialogOuvert) return;
        long now = System.currentTimeMillis();
        if (now - rechercheDernierePropositionMs < RECHERCHE_REPROPOSITION_MS) {
            logUi(null, "[BT-RECHERCHE] proposition déjà faite il y a moins de 5 min — pas de nouvelle boîte");
            return;
        }
        // Règle Paul : aucune interruption pendant une livraison.
        try {
            RegisterSessionManager sm = RegisterSessionManager.get(this);
            for (String[] k : sm.listKnownRegisters()) {
                if (k != null && k.length >= 3 && k[2] != null && !k[2].isEmpty() && sm.hasRunningDeliveryOn(k[2])) {
                    logUi(null, "[BT-RECHERCHE] proposition de recherche ignorée — livraison active");
                    return;
                }
            }
        } catch (Exception ignoredLa) {}
        if (RegisterConnectionHelper.isDiagnosticEnCours()) return;

        // Transports qui ont répondu « ouvert mais sans registre » : USB et BT seulement (pas de TCP à balayer ici).
        final java.util.ArrayList<String> choix = new java.util.ArrayList<>();
        if (transportKeysEssayes != null) {
            for (String k : transportKeysEssayes) {
                if (k == null) continue;
                String u = k.toUpperCase(java.util.Locale.ROOT);
                if ((u.startsWith("BT:") || u.startsWith("USB")) && !choix.contains(k)) choix.add(k);
            }
        }
        if (choix.isEmpty()) {
            logUi(null, "[BT-RECHERCHE] aucun transport à chercher (aucun BT/USB essayé) — pas de proposition");
            return;
        }
        final String[] libelles = new String[choix.size()];
        for (int i = 0; i < libelles.length; i++) {
            String k = choix.get(i);
            if (k.toUpperCase(java.util.Locale.ROOT).startsWith("BT:")) {
                String mac = k.substring(3);
                String nom = null;
                try {
                    android.bluetooth.BluetoothAdapter ad = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
                    if (ad != null) nom = ad.getRemoteDevice(mac).getName();
                } catch (Throwable ignoredNom) {}
                libelles[i] = "BT " + mac + (nom != null && !nom.isEmpty() ? " (" + nom + ")" : "");
            } else {
                libelles[i] = "USB";
            }
        }
        final int[] selection = {0};
        rechercheDialogOuvert = true;
        rechercheDernierePropositionMs = now;
        logUi(null, "[BT-RECHERCHE] aucun registre au node 250 — boîte « Chercher les registres » affichée (" + java.util.Arrays.toString(libelles) + ")");
        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(this)
            .setTitle("Registre introuvable")
            .setCancelable(true)
            .setOnDismissListener(d -> rechercheDialogOuvert = false)
            .setNegativeButton("Plus tard", (d, w) ->
                logUi(null, "[BT-RECHERCHE] recherche refusée par l'utilisateur (« Plus tard »)"));
        if (libelles.length == 1) {
            b.setMessage("Aucun registre ne répond au node 250 (" + libelles[0] + ").\n\n"
                + "Chercher les registres sur tous les nodes ? (peut prendre jusqu'à 2 minutes)");
        } else {
            b.setSingleChoiceItems(libelles, 0, (d, which) -> selection[0] = which);
            b.setTitle("Registre introuvable — chercher sur :");
        }
        b.setPositiveButton("Chercher", (d, w) -> lancerRechercheRegistres(choix.get(selection[0])));
        b.show();
    } catch (Throwable t) {
        rechercheDialogOuvert = false;
        android.util.Log.w("MainActivity", "proposerRechercheRegistres ERR: " + t.getMessage());
    }
}

/** Ouvre (si besoin) le transport choisi puis lance le scan de tous les nodes — celui de Configure. */
private void lancerRechercheRegistres(final String transportKey) {
    logUi(null, "[BT-RECHERCHE] recherche demandée par l'utilisateur sur " + transportKey + " (tous les nodes)");
    toast("Recherche des registres en cours…");
    new Thread(() -> {
        try {
            if (mediaTransportManager == null) mediaTransportManager = MediaTransportManager.get(this);
            TransportIo io = mediaTransportManager.getByKey(transportKey);
            if ((io == null || !io.isOpen()) && transportKey.toUpperCase(java.util.Locale.ROOT).startsWith("BT:")) {
                // La détection automatique ferme un BT qui n'a pas répondu au node 250 : on le rouvre pour balayer.
                try {
                    com.pa.lcr.lcp.MultiRegisterApiFacadeImpl facade = new com.pa.lcr.lcp.MultiRegisterApiFacadeImpl(this);
                    facade.api_btActivateMac(transportKey.substring(3), 250);
                } catch (Exception eAct) {
                    logUi(null, "[BT-RECHERCHE] réouverture BT ERR: " + eAct.getMessage());
                }
                io = mediaTransportManager.getByKey(transportKey);
            }
            if (io == null || !io.isOpen()) {
                logUi(null, "[BT-RECHERCHE] transport " + transportKey + " impossible à ouvrir — recherche annulée");
                runOnUiThread(() -> toast("Impossible d'ouvrir " + transportKey));
                return;
            }
            final TransportIo ioFinal = io;
            runOnUiThread(() -> {
                ensureActiveTransport(transportKey, "RECHERCHE_REGISTRES");
                scanRegistersWithIo(ioFinal, transportKey, null);
            });
        } catch (Exception e) {
            logUi(null, "[BT-RECHERCHE] recherche ERR: " + e.getMessage());
        }
    }, "recherche-registres").start();
}

private void ensureActiveTransport(String transportKey, String reason) {
        try {
            if (transportKey == null || transportKey.trim().isEmpty()) return;
            if (mediaTransportManager == null) mediaTransportManager = MediaTransportManager.get(this);
            if (mediaTransportManager != null) {
                // TAB_SWITCH entre deux BT différents — pas d'activateExclusive
                // chaque registre BT garde son transport actif
                if ("TAB_SWITCH".equals(reason)) {
                    String tk = transportKey.trim();
                    boolean isBt = tk.toUpperCase().startsWith("BT:");
                    if (isBt) {
                        // Vérifier si l'autre transport actif est aussi BT
                        String activeKey = mediaTransportManager.getActiveKey();
                        boolean otherIsBt = activeKey != null && activeKey.toUpperCase().startsWith("BT:");
                        if (otherIsBt && !activeKey.equalsIgnoreCase(tk)) {
                            // Deux BT différents — pas d'exclusion
                            return;
                        }
                    }
                }

                if (!"TAB_SWITCH".equals(reason) && !isTransportSwitchSafe(transportKey.trim(), reason)) {
                    return;
                }

                mediaTransportManager.activateExclusive(transportKey.trim(), (reason != null ? reason : "UI"));
            }
        } catch (Exception ignored) {}
    }

    // ✅ FIX (4 août 2026, demande Paul) — "on ne doit jamais oublier l'arrivée
    // du deeplink peu importe le transport trouvé". Cette garde vivait
    // uniquement dans ensureActiveTransport() — mais DeepLinkHandler appelle
    // AUSSI mediaTransportManager.activateExclusive() DIRECTEMENT plus loin
    // dans son flux (juste avant le oneshot start, raison
    // "DEEPLINK_ONESHOT"), contournant complètement ce garde. Extrait ici en
    // méthode publique réutilisable par MainActivity (ensureActiveTransport)
    // ET par DeepLinkHandler, pour qu'AUCUN chemin d'activation de transport
    // ne puisse contourner la règle — peu importe le média (BT/USB/TCP) et
    // peu importe le point d'entrée (USB branché, BT connecté, deep link,
    // oneshot start).
    //
    // Retourne false si une livraison est active sur le transport actuel ET
    // que le nouveau transport ne correspond pas au même registre (node+
    // #série) — dans ce cas, l'appelant ne doit PAS voler l'exclusivité.
    public boolean isTransportSwitchSafe(String newTransportKey, String reason) {
        try {
            if (newTransportKey == null || newTransportKey.trim().isEmpty()) return true;
            if (mediaTransportManager == null) mediaTransportManager = MediaTransportManager.get(this);
            if (mediaTransportManager == null) return true;

            String activeKeyBefore = mediaTransportManager.getActiveKey();
            String tkNew = newTransportKey.trim();
            if (activeKeyBefore == null || activeKeyBefore.equalsIgnoreCase(tkNew)) return true;

            // ✅ FIX (6 août 2026, concurrence) — une seule copie défensive
            // réutilisée pour les deux boucles (elles itèrent la même map).
            java.util.List<TabSpec> tabSnapshotSafe;
            synchronized (tabsByKey) { tabSnapshotSafe = new ArrayList<>(tabsByKey.values()); }

            for (TabSpec spec : tabSnapshotSafe) {
                if (spec == null || spec.transportKey == null) continue;
                if (!activeKeyBefore.equalsIgnoreCase(spec.transportKey)) continue;
                com.pa.lcr.lcp.DeliveryController dcActive =
                    com.pa.lcr.lcp.RegisterSessionManager.get(this)
                        .getController(spec.transportKey, spec.node);
                if (dcActive == null) continue;
                com.pa.lcr.lcp.DeliveryState st = dcActive.getState();
                boolean deliveryRunning = st == com.pa.lcr.lcp.DeliveryState.RUNNING_FLOWING
                        || st == com.pa.lcr.lcp.DeliveryState.RUNNING_PAUSED;
                if (!deliveryRunning) continue;

                // Livraison active trouvée sur l'ancien transport actif.
                // Le nouveau transport a-t-il le même node+#série ?
                boolean sameRegister = false;
                for (TabSpec newSpec : tabSnapshotSafe) {
                    if (newSpec == null || newSpec.transportKey == null) continue;
                    if (!tkNew.equalsIgnoreCase(newSpec.transportKey)) continue;
                    if (newSpec.node == spec.node
                            && newSpec.serialId != null && spec.serialId != null
                            && newSpec.serialId.trim().equalsIgnoreCase(spec.serialId.trim())) {
                        sameRegister = true;
                        break;
                    }
                }
                if (!sameRegister) {
                    android.util.Log.w("MainActivity", "isTransportSwitchSafe: BLOQUÉ — livraison "
                        + "active sur " + activeKeyBefore + " (node=" + spec.node + " serial="
                        + spec.serialId + "), nouveau transport " + tkNew + " n'est pas le même"
                        + " registre — exclusivité NON transférée (reason=" + reason + ")");
                    return false;
                }
                android.util.Log.i("MainActivity", "isTransportSwitchSafe: même registre "
                    + "(node=" + spec.node + " serial=" + spec.serialId + ") détecté sur "
                    + tkNew + " — bascule autorisée malgré livraison active");
            }
            return true;
        } catch (Exception e) {
            return true; // best-effort — ne jamais bloquer sur une erreur du garde lui-même
        }
    }

}
