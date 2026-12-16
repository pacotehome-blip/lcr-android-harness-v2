package com.pa.lcr.lcp;

// ═══════════════════════════════════════════════════════════════════════════
// COMPATIBILITÉ ANDROID : API 28 (Android 9) → API 35 (Android 15)
// ───────────────────────────────────────────────────────────────────────────
// Toute modification de ce fichier doit être testée sur :
//   · Android 9  (API 28) — Samsung SM-T397U         · ADB 192.168.134.105:5555
//   · Android 15 (API 35) — Samsung R52X508K2DR     · ADB 192.168.134.126:5555
//
// Règles obligatoires :
//   1. Détecter la version à l'exécution via Build.VERSION.SDK_INT
//   2. Appliquer le comportement EXPLICITEMENT par version — pas de spéculation
//   3. Ne jamais utiliser d'API introduite après API 28 sans guard de version
//   4. registerReceiver()  : RECEIVER_NOT_EXPORTED ou RECEIVER_EXPORTED sur API 34+
//   5. PendingIntent       : FLAG_IMMUTABLE sur API 31+ · FLAG_MUTABLE + guard sur API 34+
//   6. startForeground()   : type obligatoire sur API 34+ — doit matcher le manifest
//
// Constantes utiles :
//   Build.VERSION_CODES.P                 = 28  (Android 9)
//   Build.VERSION_CODES.Q                 = 29  (Android 10)
//   Build.VERSION_CODES.S                 = 31  (Android 12)
//   Build.VERSION_CODES.TIRAMISU          = 33  (Android 13)
//   Build.VERSION_CODES.UPSIDE_DOWN_CAKE  = 34  (Android 14)
//   Build.VERSION_CODES.VANILLA_ICE_CREAM = 35  (Android 15)
// ═══════════════════════════════════════════════════════════════════════════

import java.util.UUID;
import java.util.Set;
import java.util.Comparator;
import java.util.ArrayList;
import java.io.OutputStream;
import java.io.InputStream;
import org.json.JSONArray;
import android.os.Build;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;

import org.json.JSONException;

import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;

import com.pa.lcrdemo.UsbReceiver;
import com.pa.lcrdemo.UsbSession;

import com.pa.lcr.lcp.transport.BtSppTransportIo;
import com.pa.lcr.lcp.transport.MediaTransportManager;
import com.pa.lcr.lcp.transport.TransportIo;
import com.pa.lcr.lcp.storage.BtSignalStore;
import com.pa.lcr.lcp.storage.DeliveryLogStore;
import com.pa.lcr.lcp.log.LogBus;

import org.json.JSONObject;

import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.pa.lcr.lcp.transport.TransportSnapshot;
import com.pa.lcr.lcp.transport.TransportStatus;


public final class MultiRegisterApiFacadeImpl implements ApiFacade {

    private static final String ACTION_NODE_SEEN = "com.pa.lcrdemo.ACTION_NODE_SEEN";

    // ✅ FIX (4 août 2026, demande Paul — "il doit y avoir qu'un seul endroit
    // pour initier la connexion au registre") — MultiRegisterApiFacadeImpl
    // est recréé (`new`) à CHAQUE appel, à plus de 13 endroits différents
    // (DeepLinkHandler seul en crée 13+). Un verrou d'instance ne sert donc
    // à rien — chaque appelant a son propre objet, sans aucun état partagé.
    // Confirmé par log terrain : deux appels concurrents à
    // api_registerConnectAuto() (un depuis DeepLinkHandler, un depuis le
    // diagnostic déclenché juste après) se marchaient sur les pieds sur le
    // MÊME transport USB — l'un rapportait "trouvé", l'autre "abandon", en
    // même temps. Même patron que RegisterConnectionHelper.diagnosticEnCours
    // (déjà éprouvé depuis le 29 juillet pour exactement ce genre de course) :
    // verrou STATIQUE, staleness bypass si un appel précédent reste coincé.
    // ✅ AJOUTÉ (17 nov 2026, demande Paul — "il faut trouver les registres sur le 250 par défaut, si pas trouvé
    // selon les BT il faut demander de chercher les registres") — une détection AUTOMATIQUE (sans MAC cible, sans
    // #série) ne sonde que le node 250 : un registre configuré en node 1, 2 ou autre ne répond pas et le tab restait
    // vide jusqu'à un scan forcé. En cas d'échec, l'écran (MainActivity) est maintenant prévenu pour PROPOSER la
    // recherche (jamais lancée automatiquement). Un deep link (MAC / #série / lcrnode fournis) ne passe jamais par ici.
    public interface RechercheSuggereeListener { void onRechercheSuggeree(java.util.List<String> transportKeysEssayes); }
    private static volatile RechercheSuggereeListener rechercheListener;
    public static void setRechercheSuggereeListener(RechercheSuggereeListener l) { rechercheListener = l; }
    public static void clearRechercheSuggereeListener(RechercheSuggereeListener l) { if (rechercheListener == l) rechercheListener = null; }

    private static volatile boolean connectAutoEnCours = false;
    private static volatile long connectAutoStartMs = 0L;
    private static final long CONNECT_AUTO_STALE_MS = 15_000L;

    private static synchronized boolean prendreLeVerrouConnectAuto(String origine) {
        long now = System.currentTimeMillis();
        if (connectAutoEnCours) {
            long age = now - connectAutoStartMs;
            if (age < CONNECT_AUTO_STALE_MS) {
                android.util.Log.w("MultiRegisterApiFacadeImpl", origine
                    + ": connectAuto déjà en cours depuis " + age + "ms — REFUSÉ");
                return false;
            }
            android.util.Log.w("MultiRegisterApiFacadeImpl", origine
                + ": connectAuto précédent bloqué depuis " + age + "ms — reprise du verrou");
        }
        connectAutoEnCours = true;
        connectAutoStartMs = now;
        return true;
    }

    /** ✅ AJOUTÉ (20 oct 2026) — vrai si un api_registerConnectAuto est en cours (verrou non périmé). */
    public static boolean isConnectAutoEnCours() {
        return connectAutoEnCours && (System.currentTimeMillis() - connectAutoStartMs) < CONNECT_AUTO_STALE_MS;
    }

    private static synchronized void libererLeVerrouConnectAuto() {
        connectAutoEnCours = false;
        connectAutoStartMs = 0L;
    }

    private final Context appCtx;
    private final UsbManager usbManager;
    private final RegisterSessionManager sessions;
    private final MediaTransportManager mediaMgr;
    // ✅ AJOUTÉ (27 août 2026, demande Paul — "on revoit le processus
    // complet... regarde ce que fait le code") — trouvé, en suivant la
    // vraie chaîne d'appel jusqu'au bout : emitRegisterState() se
    // déclenchait INCONDITIONNELLEMENT à chaque appel de requireSession()
    // (et 5 autres points d'appel dans ce fichier), que la session soit
    // neuve ou simplement réutilisée — causant la rafale de 10 broadcasts
    // "NODE_SEEN" confirmée dans le log, juste au moment le plus chargé
    // en activité API (démarrage de livraison). Throttle simple par node
    // — n'émet plus qu'une fois par fenêtre courte, peu importe combien
    // de fois le même événement logique redéclenche l'appel en interne.
    private final java.util.concurrent.ConcurrentHashMap<Integer, Long> dernierEmitRegisterStateMs =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final long EMIT_REGISTER_STATE_THROTTLE_MS = 2000;

    // jobId -> node/from
    private final Map<String, Integer> jobToNode      = new ConcurrentHashMap<>();
    private final Map<String, Integer> jobToFrom      = new ConcurrentHashMap<>();
    private final Map<String, String>  jobToTransport = new ConcurrentHashMap<>();
    private volatile int lastNodeHint = 250;
    private volatile int lastFromHint = 255;

    private static final UUID SPP_UUID =
            UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    // =========================================================
    // BT Signal store (accès direct pour scan RSSI)
    // =========================================================
    private final BtSignalStore btSignalStore;
    private final com.pa.lcr.lcp.storage.TruckProfileStore truckProfileStore;

    private BluetoothAdapter btAdapterSafe() {
        try { return BluetoothAdapter.getDefaultAdapter(); }
        catch (Exception ignored) { return null; }
    }

    public ArrayList<BluetoothDevice> listBondedSorted() {
        BluetoothAdapter ad = btAdapterSafe();
        ArrayList<BluetoothDevice> out = new ArrayList<>();
        if (ad == null) return out;
        try {
            Set<BluetoothDevice> bonded = ad.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    if (d == null) continue;
                    String mac = d.getAddress();
                    if (mac == null || mac.trim().isEmpty()) continue;
                    out.add(d);
                }
            }
        } catch (Exception ignored) {}
        out.sort(Comparator.comparing(d -> d.getAddress().toUpperCase(Locale.ROOT)));
        return out;
    }

    private String resolveBtKeyOrActive(String bt_mac) {
        String mac = (bt_mac == null) ? "" : bt_mac.trim();
        if (!mac.isEmpty()) return MediaTransportManager.btKey(mac);
        String activeKey = MediaTransportManager.getActiveKeyStatic();
        if (activeKey != null && activeKey.startsWith("BT:")) return activeKey;
        return null;
    }

    public MultiRegisterApiFacadeImpl(Context ctx) {
        this.appCtx = ctx.getApplicationContext();
        this.usbManager = (UsbManager) this.appCtx.getSystemService(Context.USB_SERVICE);
        this.sessions = RegisterSessionManager.get(this.appCtx);
        this.mediaMgr = MediaTransportManager.get(this.appCtx);
        this.btSignalStore = new BtSignalStore(this.appCtx);
        this.truckProfileStore = new com.pa.lcr.lcp.storage.TruckProfileStore(this.appCtx);
    }

    // =========================
    // Media check
    // =========================
    @Override
    public ApiResult api_mediaCheck(String media, String bt_mac) {
        try {
            String m = (media == null) ? "usb" : media.trim().toLowerCase(Locale.ROOT);
            if (m.isEmpty()) m = "usb";
            JSONObject d = new JSONObject();
            d.put("media", m);
            if ("usb".equals(m)) {
                UsbSerialPort p = UsbSession.getPort();
                d.put("transportKey", "USB");
                d.put("connected", (p != null) ? 1 : 0);
                if (p != null) return ApiResult.ok("MediaCheck: 1 - USB connecté", d);
                return ApiResult.fail("MediaCheck: 0 - USB non connecté", "ERR_USB_NOT_CONNECTED", d);
            }
            if ("bt".equals(m) || "bluetooth".equals(m)) {
                String key = resolveBtKeyOrActive(bt_mac);
                if (key == null) {
                    d.put("connected", 0);
                    return ApiResult.fail("MediaCheck: 0 - Aucun BT actif", "ERR_NO_ACTIVE_BT", d);
                }
                d.put("transportKey", key);
                if (mediaMgr == null) {
                    d.put("connected", 0);
                    return ApiResult.fail("MediaCheck: 0 - BT non connecté", "ERR_BT_NOT_CONNECTED", d);
                }
                TransportIo io = mediaMgr.getByKey(key);
                boolean ok = (io != null && io.isOpen());
                d.put("connected", ok ? 1 : 0);
                if (ok) return ApiResult.ok("MediaCheck: 1 - BT connecté", d);
                return ApiResult.fail("MediaCheck: 0 - BT non connecté", "ERR_BT_NOT_CONNECTED", d);
            }
            if ("wifi".equals(m)) {
                d.put("connected", 0);
                return ApiResult.fail("MediaCheck: 0 - Wi-Fi non supporté (bientôt)", "ERR_WIFI_NOT_SUPPORTED", d);
            }
            d.put("connected", 0);
            return ApiResult.fail("MediaCheck: 0 - media invalide", "ERR_MEDIA_INVALID", d);
        } catch (Exception e) {
            JSONObject d = new JSONObject();
            try { d.put("detail", (e.getMessage() != null) ? e.getMessage() : e.getClass().getSimpleName()); } catch (Exception ignored) {}
            return ApiResult.fail("MediaCheck: 0 - Failed", "ERR_MEDIA_CHECK_FAILED", d);
        }
    }

    // =========================================================
    // BT LIST
    // =========================================================
    @Override
    public ApiResult api_btList() {
        if (mediaMgr == null) return ApiResult.fail("MTM null", "ERR_MEDIA_MTM_NULL");
        JSONObject d = new JSONObject();
        JSONArray bondedArr = new JSONArray();
        JSONArray runtimeArr = new JSONArray();
        try {
            for (BluetoothDevice dev : listBondedSorted()) {
                JSONObject o = new JSONObject();
                try { o.put("name", dev.getName() != null ? dev.getName() : JSONObject.NULL); } catch (Exception ignored) {}
                try { o.put("mac", dev.getAddress() != null ? dev.getAddress() : JSONObject.NULL); } catch (Exception ignored) {}
                bondedArr.put(o);
            }
        } catch (Exception e) {
            JSONObject ed = new JSONObject();
            try { ed.put("detail", e.getMessage()); } catch (Exception ignored) {}
            return ApiResult.fail("BT list failed", "ERR_BT_LIST_FAILED", ed);
        }
        try {
            for (TransportSnapshot s : mediaMgr.listSnapshots()) {
                if (s == null || s.key == null) continue;
                if (!s.key.startsWith("BT:")) continue;
                JSONObject o = new JSONObject();
                try { o.put("key", s.key); } catch (Exception ignored) {}
                try { o.put("status", s.status != null ? String.valueOf(s.status) : JSONObject.NULL); } catch (Exception ignored) {}
                runtimeArr.put(o);
            }
        } catch (Exception ignored) {}
        try { d.put("bonded", bondedArr); } catch (Exception ignored) {}
        try { d.put("runtime", runtimeArr); } catch (Exception ignored) {}
        try { d.put("activeKey", MediaTransportManager.getActiveKeyStatic()); } catch (Exception ignored) {}
        return ApiResult.ok("BT list: 1 - OK", d);
    }

    // =========================================================
    // BT ACTIVATE
    // =========================================================
    @Override
    public ApiResult api_btActivate() {
        if (mediaMgr == null) return ApiResult.fail("MTM null", "ERR_MEDIA_MTM_NULL");
        try {
            String activeKey = MediaTransportManager.getActiveKeyStatic();
            if (activeKey != null && activeKey.startsWith("BT:")) {
                TransportIo io0 = mediaMgr.getByKey(activeKey);
                if (io0 != null && io0.isOpen()) {
                    mediaMgr.activateExclusive(activeKey, "API_BT_AUTO");
                    JSONObject d = new JSONObject();
                    d.put("transportKey", activeKey);
                    d.put("activeKey", MediaTransportManager.getActiveKeyStatic());
                    return ApiResult.ok("BT activate: 1 - OK (already open)", d);
                }
            }
        } catch (Exception ignored) {}

        ArrayList<BluetoothDevice> bonded = listBondedSorted();
        if (bonded.isEmpty()) return ApiResult.fail("BT activate: 0 - Aucun BT pairé", "ERR_NO_BONDED_BT");

        JSONObject lastErr = null;
        for (BluetoothDevice dev : bonded) {
            if (dev == null) continue;
            String mac = dev.getAddress();
            if (mac == null || mac.trim().isEmpty()) continue;
            // ✅ 16 déc. 2026 (demande Paul — pages « garbage » sorties des imprimantes au démarrage) : cette boucle
            // parcourait TOUS les appareils appairés et activait le premier qui acceptait le RFCOMM ; une imprimante
            // l'accepte, puis recevait la sonde LCP. Jamais de connexion à une imprimante ici.
            if (com.pa.lcr.lcp.transport.BtFiltre.estImprimante(appCtx, dev)) continue;
            String key = MediaTransportManager.btKey(mac);
            try {
                TransportIo existing = mediaMgr.getByKey(key);
                if (existing != null && existing.isOpen()) {
                    if (!isApiTransportSwitchSafe(key)) {
                        return ApiResult.fail("BT activate: 0 - livraison active sur un autre transport",
                            "ERR_DELIVERY_ACTIVE_ELSEWHERE");
                    }
                    mediaMgr.activateExclusive(key, "API_BT_AUTO");
                    JSONObject d = new JSONObject();
                    d.put("transportKey", key);
                    d.put("activeKey", MediaTransportManager.getActiveKeyStatic());
                    return ApiResult.ok("BT activate: 1 - OK (already open)", d);
                }
            } catch (Exception ignored) {}
            BluetoothSocket sock = null;
            try {
                if (!isApiTransportSwitchSafe(key)) {
                    return ApiResult.fail("BT activate: 0 - livraison active sur un autre transport",
                        "ERR_DELIVERY_ACTIVE_ELSEWHERE");
                }
                // ✅ 1er déc. 2026 (demande Paul — « manuellement ça fonctionne, pas l'automatique ») : même ouverture que
                // Configure (btConnectSelected) : cancelDiscovery() d'abord, socket NON sécurisé d'abord (repli sécurisé si
                // non supporté). Le chemin avec MAC cible, lui, est inchangé.
                try { BluetoothAdapter adpAuto = btAdapterSafe(); if (adpAuto != null) adpAuto.cancelDiscovery(); } catch (Exception ignored) {}
                try {
                    sock = dev.createInsecureRfcommSocketToServiceRecord(SPP_UUID);
                } catch (Exception insecureNonSupporte) {
                    sock = dev.createRfcommSocketToServiceRecord(SPP_UUID);
                }
                sock.connect();
                InputStream in = sock.getInputStream();
                OutputStream out = sock.getOutputStream();
                mediaMgr.onBtConnected(dev, sock, in, out, "BT ready (API)");
                boolean ok = mediaMgr.activateExclusive(key, "API_BT_AUTO");
                if (!ok) {
                    try { sock.close(); } catch (Exception ignored2) {}
                    return ApiResult.fail("BT activate failed", "ERR_BT_ACTIVATE_FAILED");
                }
                JSONObject d = new JSONObject();
                d.put("transportKey", key);
                d.put("activeKey", MediaTransportManager.getActiveKeyStatic());
                return ApiResult.ok("BT activate: 1 - OK", d);
            } catch (Exception e) {
                try { if (sock != null) sock.close(); } catch (Exception ignored) {}
                lastErr = new JSONObject();
                try { lastErr.put("mac", mac); } catch (Exception ignored) {}
                try { lastErr.put("detail", e.getMessage()); } catch (Exception ignored) {}
            }
        }
        if (lastErr != null) return ApiResult.fail("BT activate: 0 - Connexion échouée", "ERR_BT_CONNECT_FAILED", lastErr);
        return ApiResult.fail("BT activate: 0 - Connexion échouée", "ERR_BT_CONNECT_FAILED");
    }

    // =========================================================
    // ✅ BT ACTIVATE — MAC CIBLE (deep link)
    // =========================================================
    // ✅ AJOUTÉ (14 oct 2026, demande Paul — "si on a un mac dans le deeplink
    // aller chercher ce mac et rien d'autre"). api_btActivate() parcourt TOUS
    // les appareils appairés de la tablette et active le premier qui accepte la
    // connexion RFCOMM, sans vérifier que c'est un registre (logcat du 14 oct
    // 10:21:55 : …91:3A activé ; l'imprimante recevait aussi des octets LCP).
    // Ici : cette MAC, et aucune autre. Non appairée ou connexion refusée =
    // échec explicite, jamais un autre appareil.
    public ApiResult api_btActivateMac(String macCible, int node) {
        if (mediaMgr == null) return ApiResult.fail("MTM null", "ERR_MEDIA_MTM_NULL");
        final String mac = (macCible == null) ? "" : macCible.trim();
        if (mac.isEmpty()) return ApiResult.fail("BT activate (MAC): 0 - MAC vide", "ERR_BT_MAC_EMPTY");
        final String key = MediaTransportManager.btKey(mac);
        try {
            TransportIo existing = mediaMgr.getByKey(key);
            if (existing != null && existing.isOpen()) {
                if (!isApiTransportSwitchSafe(key)) {
                    return ApiResult.fail("BT activate: 0 - livraison active sur un autre transport",
                        "ERR_DELIVERY_ACTIVE_ELSEWHERE");
                }
                mediaMgr.activateExclusive(key, "API_BT_AUTO_MAC");
                JSONObject d = new JSONObject();
                d.put("transportKey", key);
                d.put("activeKey", MediaTransportManager.getActiveKeyStatic());
                LogBus.api(node, "[BT-RECHERCHE] " + key + " déjà ouvert — activé (aucun autre appareil essayé)");
                return ApiResult.ok("BT activate: 1 - OK (already open)", d);
            }
        } catch (Exception ignored) {}

        BluetoothDevice dev = null;
        for (BluetoothDevice cand : listBondedSorted()) {
            if (cand != null && mac.equalsIgnoreCase(cand.getAddress())) { dev = cand; break; }
        }
        if (dev == null) {
            LogBus.api(node, "[BT-RECHERCHE] " + key + " non appairé à la tablette — aucun autre appareil essayé");
            return ApiResult.fail("BT activate: 0 - MAC cible non appairée", "ERR_BT_TARGET_NOT_BONDED");
        }
        BluetoothSocket sock = null;
        try {
            if (!isApiTransportSwitchSafe(key)) {
                return ApiResult.fail("BT activate: 0 - livraison active sur un autre transport",
                    "ERR_DELIVERY_ACTIVE_ELSEWHERE");
            }
            try { BluetoothAdapter adp = btAdapterSafe(); if (adp != null) adp.cancelDiscovery(); } catch (Exception ignored) {}
            sock = dev.createRfcommSocketToServiceRecord(SPP_UUID);
            sock.connect();
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();
            mediaMgr.onBtConnected(dev, sock, in, out, "BT ready (API)");
            boolean ok = mediaMgr.activateExclusive(key, "API_BT_AUTO_MAC");
            if (!ok) {
                try { sock.close(); } catch (Exception ignored2) {}
                LogBus.api(node, "[BT-RECHERCHE] " + key + " connecté mais activation refusée");
                return ApiResult.fail("BT activate failed", "ERR_BT_ACTIVATE_FAILED");
            }
            JSONObject d = new JSONObject();
            d.put("transportKey", key);
            d.put("activeKey", MediaTransportManager.getActiveKeyStatic());
            LogBus.api(node, "[BT-RECHERCHE] " + key + " connecté (RFCOMM) — aucun autre appareil essayé");
            return ApiResult.ok("BT activate: 1 - OK", d);
        } catch (Exception e) {
            try { if (sock != null) sock.close(); } catch (Exception ignored) {}
            LogBus.api(node, "[BT-RECHERCHE] " + key + " connexion RFCOMM refusée — " + e.getMessage()
                + " — aucun autre appareil essayé");
            JSONObject d = new JSONObject();
            try { d.put("mac", mac); } catch (Exception ignored) {}
            try { d.put("detail", e.getMessage()); } catch (Exception ignored) {}
            return ApiResult.fail("BT activate: 0 - Connexion échouée", "ERR_BT_CONNECT_FAILED", d);
        }
    }

    // =========================================================
    // ✅ BT DISCONNECT
    // =========================================================
    @Override
    public ApiResult api_btDisconnect(String bt_mac) {
        try {
            if (mediaMgr == null) return ApiResult.fail("BT disconnect: 0 - MTM null", "ERR_MEDIA_MTM_NULL");
            String key = (bt_mac != null && !bt_mac.trim().isEmpty())
                    ? MediaTransportManager.btKey(bt_mac.trim())
                    : MediaTransportManager.getActiveKeyStatic();
            if (key == null || !key.startsWith("BT:"))
                return ApiResult.fail("BT disconnect: 0 - Aucun BT actif", "ERR_NO_ACTIVE_BT");
            String mac = key.substring(3);
            mediaMgr.onBtDisconnected(mac, "API disconnect");
            JSONObject d = new JSONObject();
            d.put("transportKey", key);
            d.put("mac",          mac);
            d.put("disconnected", 1);
            return ApiResult.ok("BT disconnect: 1 - OK", d);
        } catch (Exception e) {
            JSONObject d = new JSONObject();
            try { d.put("detail", e.getMessage()); } catch (Exception ignored) {}
            return ApiResult.fail("BT disconnect: 0 - " + e.getMessage(), "ERR_BT_DISCONNECT", d);
        }
    }

    // =========================================================
    // ✅ BT RESET
    // =========================================================
    @Override
    public ApiResult api_btReset(String bt_mac) {
        try {
            if (mediaMgr == null) return ApiResult.fail("BT reset: 0 - MTM null", "ERR_MEDIA_MTM_NULL");
            String key = (bt_mac != null && !bt_mac.trim().isEmpty())
                    ? MediaTransportManager.btKey(bt_mac.trim())
                    : MediaTransportManager.getActiveKeyStatic();
            String mac = (key != null && key.startsWith("BT:")) ? key.substring(3) : null;
            // Déconnecter
            if (mac != null) {
                try { mediaMgr.onBtDisconnected(mac, "API reset"); } catch (Exception ignored) {}
            }
            // Purger la session LCP sur le node par défaut
            // clearNode non disponible — on purge via sessions reset

            // Pas de clearNode — on invalide via getOrCreate pour forcer recréation
                try {
                    String activeKey = MediaTransportManager.getActiveKeyStatic();
                    if (activeKey != null && mediaMgr != null) {
                    TransportIo io = mediaMgr.getByKey(activeKey);
                if (io != null) sessions.getOrCreate(activeKey, lastNodeHint > 0 ? lastNodeHint : 250, lastFromHint, io);
                }
            } catch (Exception ignored) {}

            // Réinitialiser jobToTransport pour ce transport
            if (key != null) {
                jobToTransport.entrySet().removeIf(e -> key.equals(e.getValue()));
            }
            JSONObject d = new JSONObject();
            d.put("transportKey", key != null ? key : "");
            d.put("mac",          mac != null ? mac : "");
            d.put("reset",        1);
            return ApiResult.ok("BT reset: 1 - OK", d);
        } catch (Exception e) {
            JSONObject d = new JSONObject();
            try { d.put("detail", e.getMessage()); } catch (Exception ignored) {}
            return ApiResult.fail("BT reset: 0 - " + e.getMessage(), "ERR_BT_RESET", d);
        }
    }

    // =========================================================
    // ✅ BT SIGNAL GET — lecture DB + live IO snapshot
    // =========================================================
    @Override
    public ApiResult api_btSignalGet(String bt_mac) {
        try {
            JSONObject result = new JSONObject();

            // Résoudre la MAC cible
            String mac = null;
            if (bt_mac != null && !bt_mac.trim().isEmpty()) {
                mac = bt_mac.trim().toUpperCase(Locale.ROOT);
            } else {
                String activeKey = MediaTransportManager.getActiveKeyStatic();
                if (activeKey != null && activeKey.startsWith("BT:")) {
                    mac = activeKey.substring(3).trim().toUpperCase(Locale.ROOT);
                }
            }

            if (mac == null || mac.isEmpty()) {
                // Retourner tous les signaux connus
                JSONArray all = mediaMgr.getAllBtSignals();
                result.put("all", all);
                result.put("count", all.length());
                result.put("activeKey", MediaTransportManager.getActiveKeyStatic());
                return ApiResult.ok("BT Signal: 1 - OK (all)", result);
            }

            // Signal DB (RSSI + IO historique)
            JSONObject dbSignal = mediaMgr.getBtSignal(mac);

            // Live IO snapshot (temps réel, sans DB)
            String key = MediaTransportManager.btKey(mac);
            BtSppTransportIo.IoSnapshot live = mediaMgr.getLiveIoSnapshot(key);

            result.put("mac", mac);
            result.put("transportKey", key);
            result.put("activeKey", MediaTransportManager.getActiveKeyStatic());
            result.put("connected", mediaMgr.getByKey(key) != null ? 1 : 0);

            // Données DB
            if (dbSignal != null) {
                result.put("rssi", dbSignal.opt("rssi"));
                result.put("rssi_quality", dbSignal.optString("rssi_quality", "INCONNU"));
                result.put("last_scan_ms", dbSignal.opt("last_scan_ms"));
                result.put("io_score_db", dbSignal.optString("io_score", "INCONNU"));
                result.put("io_errors_db", dbSignal.optInt("io_errors", 0));
                result.put("io_timeouts_db", dbSignal.optInt("io_timeouts", 0));
                result.put("io_latency_avg_ms_db", dbSignal.optInt("io_latency_avg_ms", 0));
                result.put("io_samples_db", dbSignal.optInt("io_samples", 0));
                result.put("last_io_sample_ms", dbSignal.opt("last_io_sample_ms"));
            } else {
                result.put("rssi", JSONObject.NULL);
                result.put("rssi_quality", "INCONNU");
                result.put("last_scan_ms", JSONObject.NULL);
                result.put("io_score_db", "INCONNU");
            }

            // Live IO (session courante)
            if (live != null) {
                String liveScore = BtSignalStore.ioQuality(
                        live.errors, live.timeouts, live.samples, live.latencyAvgMs);
                result.put("io_score_live", liveScore);
                result.put("io_errors_live", live.errors);
                result.put("io_timeouts_live", live.timeouts);
                result.put("io_latency_avg_ms_live", live.latencyAvgMs);
                result.put("io_samples_live", live.samples);
                result.put("session_start_ms", live.sessionStartMs);
            } else {
                result.put("io_score_live", "INCONNU");
                result.put("io_errors_live", 0);
                result.put("io_timeouts_live", 0);
                result.put("io_latency_avg_ms_live", 0);
                result.put("io_samples_live", 0);
                result.put("session_start_ms", JSONObject.NULL);
            }

            return ApiResult.ok("BT Signal: 1 - OK", result);

        } catch (Exception e) {
            JSONObject d = new JSONObject();
            try { d.put("detail", e.getMessage() != null ? e.getMessage() : ""); } catch (Exception ignored) {}
            return ApiResult.fail("BT Signal: 0 - Failed", "ERR_BT_SIGNAL_FAILED", d);
        }
    }

    // =========================================================
    // ✅ BT SIGNAL SCAN — scan RSSI ponctuel via startDiscovery()
    // ⚠️ Bloqué si livraison active (sauf perte de connexion)
    // =========================================================
    @Override
    public ApiResult api_btSignalScan(String bt_mac) {
        try {
            // 1) Guard: bloqué si livraison active ET connexion OK
            boolean deliveryActive = isAnyDeliveryActive();
            boolean connectionLost = isBtConnectionLost();

            if (deliveryActive && !connectionLost) {
                JSONObject d = new JSONObject();
                d.put("delivery_active", 1);
                d.put("connection_lost", 0);
                d.put("suggestion", "Scan RSSI bloqué pendant livraison active. Réessayer après Terminer.");
                return ApiResult.fail(
                        "BT Signal Scan: 0 - Bloqué (livraison active)",
                        "ERR_SCAN_BLOCKED_DELIVERY_ACTIVE",
                        d
                );
            }

            BluetoothAdapter adapter = btAdapterSafe();
            if (adapter == null) {
                return ApiResult.fail("BT Signal Scan: 0 - Bluetooth non disponible", "ERR_BT_NOT_AVAILABLE");
            }

            if (!adapter.isEnabled()) {
                return ApiResult.fail("BT Signal Scan: 0 - Bluetooth désactivé", "ERR_BT_DISABLED");
            }

            // 2) Déterminer les MACs cibles (pairées)
            ArrayList<BluetoothDevice> targets = new ArrayList<>();
            if (bt_mac != null && !bt_mac.trim().isEmpty()) {
                // MAC spécifique
                String targetMac = bt_mac.trim().toUpperCase(Locale.ROOT);
                for (BluetoothDevice dev : listBondedSorted()) {
                    if (targetMac.equals(dev.getAddress().toUpperCase(Locale.ROOT))) {
                        targets.add(dev);
                        break;
                    }
                }
                if (targets.isEmpty()) {
                    JSONObject d = new JSONObject();
                    d.put("mac", targetMac);
                    return ApiResult.fail("BT Signal Scan: 0 - MAC non pairée", "ERR_BT_MAC_NOT_BONDED", d);
                }
            } else {
                targets.addAll(listBondedSorted());
            }

            if (targets.isEmpty()) {
                return ApiResult.fail("BT Signal Scan: 0 - Aucun appareil pairé", "ERR_NO_BONDED_BT");
            }
            // 3) Scan via startDiscovery() — fonctionne même avec SPP actif
            final JSONArray scanned = new JSONArray();
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicReference<BroadcastReceiver> receiverRef = new AtomicReference<>();

            // MACs attendues
            final Set<String> expectedMacs = new java.util.HashSet<>();
            for (BluetoothDevice dev : targets) {
                expectedMacs.add(dev.getAddress().toUpperCase(Locale.ROOT));
            }
            final Set<String> foundMacs = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    try {
                        String action = intent.getAction();
                        if (BluetoothDevice.ACTION_FOUND.equals(action)) {
                            BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                            if (dev == null) return;
                            String foundMac = dev.getAddress().toUpperCase(Locale.ROOT);
                            if (!expectedMacs.contains(foundMac)) return;

                            int rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE);
                            String quality = BtSignalStore.rssiQuality(rssi);

                            // Persister en DB
                            mediaMgr.onBtRssiScanned(foundMac, rssi, deliveryActive);

                            // Accumuler résultat
                            JSONObject row = new JSONObject();
                            try {
                                row.put("mac", foundMac);
                                ajouterQualiteLiaison(row, foundMac);
                                row.put("name", dev.getName() != null ? dev.getName() : JSONObject.NULL);
                                row.put("rssi", rssi);
                                row.put("rssi_quality", quality);
                                row.put("ts_ms", System.currentTimeMillis());
                            } catch (Exception ignored) {}
                            synchronized (scanned) { scanned.put(row); }

                            foundMacs.add(foundMac);

                            // Tous trouvés -> arrêter tôt
                            if (foundMacs.containsAll(expectedMacs)) {
                                latch.countDown();
                            }

                        } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action)) {
                            latch.countDown();
                        }
                    } catch (Exception ignored) {}
                }
            };
            receiverRef.set(receiver);

            IntentFilter filter = new IntentFilter();
            filter.addAction(BluetoothDevice.ACTION_FOUND);
            filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
            // Android 9-13 : sans flag · Android 14+ : RECEIVER_EXPORTED requis
            // BluetoothDevice.ACTION_FOUND est un broadcast système — RECEIVER_EXPORTED
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                appCtx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                appCtx.registerReceiver(receiver, filter);
            }

            // ✅ 19 nov 2026 (demande Paul — « je veux la qualité du signal ») : cancelDiscovery() est asynchrone ;
            // relancer startDiscovery() tout de suite était refusé (false) → « DB fallback » → -999 / INCONNU.
            // On attend la fin de l'annulation puis on réessaie (3 essais), et on journalise la raison si ça refuse encore.
            if (adapter.isDiscovering()) {
                adapter.cancelDiscovery();
                for (int w = 0; w < 20 && adapter.isDiscovering(); w++) { try { Thread.sleep(100); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; } }
            }
            boolean scanStarted = false;
            for (int essai = 1; essai <= 3 && !scanStarted; essai++) {
                scanStarted = adapter.startDiscovery();
                if (!scanStarted) {
                    try { Thread.sleep(700); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
            }
            if (!scanStarted) {
                try {
                    boolean permScan = Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                        || appCtx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                    boolean permLoc = appCtx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                    android.location.LocationManager lm = (android.location.LocationManager) appCtx.getSystemService(Context.LOCATION_SERVICE);
                    boolean locOn = lm != null && (Build.VERSION.SDK_INT < Build.VERSION_CODES.P ? lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) : lm.isLocationEnabled());
                    com.pa.lcr.lcp.log.LogBus.api(0, "[BT-RSSI] startDiscovery() REFUSÉ après 3 essais — BLUETOOTH_SCAN=" + permScan
                        + " LOCALISATION(permission)=" + permLoc + " LOCALISATION(service actif)=" + locOn
                        + " découverte en cours=" + adapter.isDiscovering() + " SDK=" + Build.VERSION.SDK_INT);
                } catch (Exception ignoredDiag) {}
            }
            if (!scanStarted) {
                JSONArray dbScanned = new JSONArray();
                for (BluetoothDevice dev : targets) {
                    String devMac = dev.getAddress().toUpperCase(Locale.ROOT);
                    JSONObject last = btSignalStore.getLatestByMac(devMac);
                    JSONObject row = new JSONObject();
                    row.put("mac", devMac);
                    row.put("name", dev.getName() != null ? dev.getName() : JSONObject.NULL);
                    row.put("rssi", last != null ? last.optInt("rssi", -999) : -999);
                    row.put("rssi_quality", last != null ? last.optString("rssi_quality", "INCONNU") : "INCONNU");
                    ajouterQualiteLiaison(row, devMac);
                    row.put("source", "DB_LAST");
                    row.put("ts_ms", System.currentTimeMillis());
                    dbScanned.put(row);
                }
                JSONObject result = new JSONObject();
                result.put("scanned", dbScanned);
                result.put("count", dbScanned.length());
                result.put("completed", 0);
                result.put("mode", "DB_FALLBACK");
                result.put("delivery_active", deliveryActive ? 1 : 0);
                return ApiResult.ok("BT Signal Scan: 1 - OK (DB fallback)", result);
            }
            // Attendre résultats (max 12 secondes)
            boolean completed = latch.await(12, TimeUnit.SECONDS);

            // Cleanup
            try { adapter.cancelDiscovery(); } catch (Exception ignored) {}
            try { appCtx.unregisterReceiver(receiver); } catch (Exception ignored) {}

            // 4) Construire réponse
            JSONObject result = new JSONObject();
            result.put("scanned", scanned);
            result.put("count", scanned.length());
            result.put("completed", completed ? 1 : 0);
            result.put("delivery_active", deliveryActive ? 1 : 0);
            result.put("connection_lost", connectionLost ? 1 : 0);

            if (scanned.length() == 0) {
                return ApiResult.fail(
                        "BT Signal Scan: 0 - Aucun appareil trouvé dans le scan",
                        "ERR_BT_SCAN_NO_RESULT",
                        result
                );
            }

            return ApiResult.ok("BT Signal Scan: 1 - OK", result);

        } catch (Exception e) {
            JSONObject d = new JSONObject();
            try { d.put("detail", e.getMessage() != null ? e.getMessage() : ""); } catch (Exception ignored) {}
            return ApiResult.fail("BT Signal Scan: 0 - Failed", "ERR_BT_SCAN_FAILED", d);
        }
    }

    // =========================================================
    // Helpers signal
    // =========================================================

    /** ✅ 19 nov 2026 — qualité RÉELLE de la liaison (erreurs, délais, latence des échanges LCP) quand le registre est connecté :
     *  disponible même quand la découverte radio (RSSI) est refusée par Android. */
    private void ajouterQualiteLiaison(JSONObject row, String mac) {
        try {
            BtSppTransportIo.IoSnapshot live = mediaMgr.getLiveIoSnapshot(MediaTransportManager.btKey(mac));
            if (live == null || live.samples <= 0) return;
            row.put("io_quality", BtSignalStore.ioQuality(live.errors, live.timeouts, live.samples, live.latencyAvgMs));
            row.put("io_latency_ms", live.latencyAvgMs);
            row.put("io_errors", live.errors + live.timeouts);
            row.put("io_samples", live.samples);
        } catch (Exception ignored) {}
    }

    /** Vérifie si au moins une livraison est active (sur n'importe quel controller) */
    private boolean isAnyDeliveryActive() {
        try {
            if (sessions == null) return false;
            // On vérifie via le tick snapshot de chaque transport connu
            for (TransportSnapshot snap : mediaMgr.listSnapshots()) {
                if (snap == null || snap.key == null) continue;
                DeliveryController dc = sessions.getController(snap.key, lastNodeHint);
                if (dc != null && dc.isDeliveryActive()) return true;
            }
        } catch (Exception e) {
            // ✅ FIX (4 août 2026, demande Paul : "ne jamais courcircuiter le
            // processus en cours") — ce garde protège api_btSignalScan() contre
            // un scan pendant une livraison active. Avant ce fix, une exception
            // ici retournait silencieusement false ("aucune livraison active"),
            // DÉSACTIVANT la protection au lieu de la faire échouer côté sûr.
            // Maintenant : loggé ET on suppose qu'une livraison POURRAIT être
            // active (fail-safe) plutôt que de laisser passer un scan qui
            // pourrait interrompre une livraison réelle.
            com.pa.lcr.lcp.log.LogBus.err(-1,
                "MultiRegisterApiFacadeImpl.isAnyDeliveryActive", e);
            return true;
        }
        return false;
    }

    /** Vérifie si la connexion BT active est perdue */
    private boolean isBtConnectionLost() {
        try {
            String activeKey = MediaTransportManager.getActiveKeyStatic();
            if (activeKey == null || !activeKey.startsWith("BT:")) return false;
            TransportIo io = mediaMgr.getByKey(activeKey);
            return (io == null || !io.isOpen());
        } catch (Exception ignored) {
            return false;
        }
    }

    // =========================================================
    // Media Auto-Connect
    // =========================================================
    public ApiResult api_mediaAutoConnect(Integer lcrnode_dec, Integer from_dec) {
        int node = normNode(lcrnode_dec);
        int from = normFrom(from_dec);
        try {
            String activeKey = MediaTransportManager.getActiveKeyStatic();
            if (activeKey != null && !activeKey.trim().isEmpty()) {
                TransportIo io = (mediaMgr != null) ? mediaMgr.getByKey(activeKey) : null;
                if (io != null && io.isOpen()) {
                    DeliveryController dc = sessions.getOrCreate(activeKey, node, from, io);
                    if (dc != null) {
                        JSONObject d = new JSONObject();
                        d.put("media", mediaLabelFromKey(activeKey));
                        d.put("transportKey", activeKey);
                        return ApiResult.ok("Media auto-connect: 1 - OK (already connected)", d);
                    }
                }
            }
        } catch (Exception ignored) {}
        try {
            boolean hasBtRuntime = false;
            if (mediaMgr != null) {
                for (TransportSnapshot s : mediaMgr.listSnapshots()) {
                    if (s != null && s.key != null && s.key.startsWith("BT:")) { hasBtRuntime = true; break; }
                }
                if (!hasBtRuntime) api_btActivate();
            }
        } catch (Exception ignored) {}
        if (mediaMgr != null) {
            for (TransportSnapshot snap : mediaMgr.listSnapshots()) {
                if (snap == null || snap.key == null || !snap.key.startsWith("BT:")) continue;
                try {
                    if (!isApiTransportSwitchSafe(snap.key)) continue;
                    mediaMgr.activateExclusive(snap.key, "API_AUTO_CONNECT");
                    TransportIo io = mediaMgr.getByKey(snap.key);
                    if (io != null && io.isOpen()) {
                        DeliveryController dc = sessions.getOrCreate(snap.key, node, from, io);
                        if (dc != null) {
                            ApiResult r = dc.api_connectLcp();
                            if (r != null && r.code == 1) {
                                JSONObject d = new JSONObject();
                                d.put("media", "bt");
                                d.put("transportKey", snap.key);
                                return ApiResult.ok("Media auto-connect: 1 - OK (BT)", d);
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        try {
            TransportIo io = (mediaMgr != null) ? mediaMgr.getByKey(MediaTransportManager.KEY_USB) : null;
            if (io != null && io.isOpen()) {
                DeliveryController dc = sessions.getOrCreate(MediaTransportManager.KEY_USB, node, from, io);
                if (dc != null) {
                    JSONObject d = new JSONObject();
                    d.put("media", "usb");
                    d.put("transportKey", "USB");
                    return ApiResult.ok("Media auto-connect: 1 - OK (USB)", d);
                }
            }
            ApiResult ping = api_openPingUsb();
            if (ping != null && ping.code == 1) {
                TransportIo io2 = (mediaMgr != null) ? mediaMgr.getByKey(MediaTransportManager.KEY_USB) : null;
                if (io2 != null && io2.isOpen()) {
                    DeliveryController dc2 = sessions.getOrCreate(MediaTransportManager.KEY_USB, node, from, io2);
                    if (dc2 != null) {
                        JSONObject d = new JSONObject();
                        d.put("media", "usb");
                        d.put("transportKey", "USB");
                        return ApiResult.ok("Media auto-connect: 1 - OK (USB after open)", d);
                    }
                }
            }
        } catch (Exception ignored) {}
        return ApiResult.fail("Media auto-connect: 0 - No media available", "ERR_NO_MEDIA_AVAILABLE");
    }

    // =========================================================
    // LCP CONNECT — MEDIA-AWARE
    // =========================================================
    @Override
    public ApiResult api_connectLcp(Integer lcrnode_dec, Integer from_dec, String media, String bt_mac) {
        int node = normNode(lcrnode_dec);
        int from = normFrom(from_dec);
        String m = (media == null) ? null : media.trim().toLowerCase(Locale.ROOT);
        if (m == null || m.isEmpty()) {
            String activeKey = MediaTransportManager.getActiveKeyStatic();
            m = (activeKey != null && activeKey.startsWith("BT:")) ? "bt" : "usb";
        }
        if ("usb".equals(m)) {
            DeliveryController dc = requireSession(node, from);
            if (dc == null) return ApiResult.fail("Connect LCP: 0 - USB non prêt.", "ERR_USB_PORT_NOT_READY");
            return dc.api_connectLcp();
        }
        if ("bt".equals(m) || "bluetooth".equals(m)) {
            String key = resolveBtKeyOrActive(bt_mac);
            if (key == null) return ApiResult.fail("Connect LCP: 0 - Aucun BT actif (appelle bt/activate)", "ERR_NO_ACTIVE_BT");
            TransportIo io = (mediaMgr != null) ? mediaMgr.getByKey(key) : null;
            if (io == null || !io.isOpen()) return ApiResult.fail("Connect LCP: 0 - BT non connecté", "ERR_BT_NOT_CONNECTED");
            DeliveryController dc = sessions.getOrCreate(key, node, from, io);
            if (dc == null) return ApiResult.fail("Connect LCP: 0 - Controller introuvable", "NO_CONTROLLER");
            String serial = sessions.getExpectedSerial(node);
            try { emitRegisterState(node, from, serial, key, null, false); } catch (Exception ignored) {}
            return dc.api_connectLcp();
        }
        return ApiResult.fail("Connect LCP: 0 - media invalide", "ERR_MEDIA_INVALID");
    }

    // =========================================================
    // CONNECT-AUTO
    // =========================================================
    @Override
    public ApiResult api_registerConnectAuto(String serialId, Integer lcrnode) {
        return api_registerConnectAuto(serialId, lcrnode, null);
    }

    // ✅ AJOUTÉ (14 oct 2026, demande Paul) — btMacCible non vide (deep link avec
    // btmac) : la recherche se limite à CETTE MAC (ni USB, ni TCP, ni un autre
    // appareil BT). btMacCible null/vide : comportement inchangé.
    public ApiResult api_registerConnectAuto(String serialId, Integer lcrnode, String btMacCible) {
        // ✅ FIX (4 août 2026) — voir commentaire du verrou plus haut. Un seul
        // appel à la fois, peu importe combien d'endroits différents dans le
        // code appellent cette méthode.
        if (!prendreLeVerrouConnectAuto("api_registerConnectAuto")) {
            JSONObject d = new JSONObject();
            try { d.put("reason", "connexion déjà en cours ailleurs — réessaie dans un instant"); } catch (Exception ignored) {}
            return ApiResult.fail("Register connect-auto: 0 - Connexion déjà en cours", "ERR_CONNECT_AUTO_BUSY", d);
        }
        try {
            return api_registerConnectAutoLocked(serialId, lcrnode, btMacCible);
        } finally {
            libererLeVerrouConnectAuto();
        }
    }

    private ApiResult api_registerConnectAutoLocked(String serialId, Integer lcrnode, String btMacCible) {
        final int from = 255;
        final boolean hasNode = (lcrnode != null && lcrnode.intValue() != 0);
        final boolean hasSerial = (serialId != null && !serialId.trim().isEmpty());
        final int node = hasNode ? normNode(lcrnode) : normNode(lastNodeHint);

        if (!hasNode && !hasSerial) {
            // ok
        } else if (!hasNode && hasSerial) {
            // ✅ Serial sans node — essayer le node par défaut (lastNodeHint ou 250)
            // Si non trouvé, suggérer scan-auto
        }

        ArrayList<String> tried = new ArrayList<>();
        // ✅ FIX CRITIQUE (12 août 2026, demande Paul — "si l'apk a un tab
        // déjà présent, on n'a pas besoin de repasser la connexion au
        // complet, juste dans la condition que le registre n'est plus
        // disponible" — précisé ensuite : "la session doit valider le
        // #série et le node, le transport peut changer, s'il change c'est
        // là qu'on fait un nouveau tab et supprime l'ancien") — trouvé :
        // cette méthode sautait DIRECTEMENT dans la boucle complète de
        // découverte SANS JAMAIS vérifier d'abord si une session valide
        // existait déjà. Corrigé avec findLiveControllerByNodeAndSerial()
        // — cherche une VRAIE session vivante par #série+node, peu importe
        // le transport ACTUEL (pas le dernier transport épinglé,
        // potentiellement périmé) — si le transport a changé depuis,
        // cette recherche le trouve quand même correctement, puisqu'elle
        // compare le node+#série réels de chaque session vivante, pas un
        // mapping externe. La découverte complète (et la migration de tab
        // qui s'ensuit ailleurs dans le code si le transport diffère) ne
        // se déclenche maintenant que si aucune session vivante ne
        // correspond — le registre est alors vraiment plus disponible.
        if (hasSerial) {
            try {
                DeliveryController dcExistant = sessions.findLiveControllerByNodeAndSerial(node, serialId);
                if (dcExistant != null) {
                    JSONObject dReuse = new JSONObject();
                    try {
                        dReuse.put("reused_existing_session", true);
                        dReuse.put("node", node);
                        dReuse.put("serial", serialId);
                    } catch (Exception ignored) {}
                    return ApiResult.ok("Register connect-auto: 1 - Session existante réutilisée", dReuse);
                }
            } catch (Exception ignored) {}
        }
        // ✅ FIX (4 août 2026, demande Paul — "je veux le détail complet de
        // chaque tentative de connexion sur chaque transport") — trace
        // maintenant, pour CHAQUE candidat essayé, ce qui s'est réellement
        // passé (transport ouvert ou non, #série trouvé ou non, correspond ou
        // pas) — attaché au résultat qu'il soit un succès ou un échec, pour
        // que l'écran Diagnostic puisse afficher le détail réel au lieu d'un
        // simple "Recherche... (1/3)" opaque.
        JSONArray attemptsDetail = new JSONArray();
        final boolean cibleBt = (btMacCible != null && !btMacCible.trim().isEmpty());
        // ✅ AJOUTÉ (14 oct 2026, demande Paul — visibilité Support) — début de recherche.
        try { LogBus.api(node, "[BT-RECHERCHE] début — "
            + (cibleBt ? "MAC cible=" + btMacCible.trim() + " (aucun autre appareil ne sera essayé)" : "sans MAC cible (recherche USB→BT→TCP)")
            + " série=" + (hasSerial ? serialId.trim() : "(aucune)") + " node=" + node); } catch (Exception ignoredLog) {}
        ArrayList<String> candidates = cibleBt
            ? listCandidateTransportKeysForBtCible(btMacCible.trim(), node)
            : listCandidateTransportKeysForAutoConnect();
        // ✅ FIX (4 août 2026) — inclut les échecs de CONSTRUCTION de la liste
        // de candidats elle-même (ex. USB jamais essayé car api_openPingUsb()
        // a échoué avant même d'atteindre la boucle ci-dessous) — sans ça,
        // ces transports disparaissaient complètement du détail affiché à
        // Diagnostic, donnant l'impression fausse qu'ils n'avaient jamais été
        // considérés du tout.
        for (JSONObject f : lastCandidateBuildFailures) attemptsDetail.put(f);

        for (String key : candidates) {
            if (key == null || key.trim().isEmpty()) continue;
            String transportKey = key.trim();
            TransportIo io = null;
            String attemptOutcome;
            try {
                if (mediaMgr != null) {
                    // ✅ FIX (4 août 2026, demande Paul — "on veut éviter de
                    // courcircuiter une livraison en cours si on ajoute un
                    // nouveau registre sur un nouveau tab. mais ça il doit le
                    // laisser passer") — avant ce fix, ce candidat était
                    // complètement SAUTÉ (continue) si une livraison tournait
                    // sur un autre transport, empêchant même la simple
                    // découverte d'un NOUVEAU registre différent. Corrigé :
                    // on ne vole plus l'exclusivité (activateExclusive() reste
                    // sauté si ce n'est pas sûr — la livraison en cours garde
                    // son transport), mais la découverte continue quand même
                    // avec le transport tel quel. S'il n'est pas réellement
                    // utilisable sans exclusivité, la lecture échouera
                    // naturellement plus bas (io fermé/non actif) — pas besoin
                    // de bloquer artificiellement en amont.
                    if (isApiTransportSwitchSafe(transportKey)) {
                        try { mediaMgr.activateExclusive(transportKey, "REGISTER_CONNECT_AUTO"); } catch (Exception ignored) {}
                    }
                    io = mediaMgr.getByKey(transportKey);
                }
            } catch (Exception ignored) {}
            tried.add(transportKey);
            if (io == null || !safeIsOpen(io)) {
                attemptOutcome = "transport fermé/indisponible";
                attemptsDetail.put(buildAttemptDetail(transportKey, attemptOutcome, null));
                traceRechercheBt(node, transportKey, attemptOutcome);
                continue;
            }

            String serial = probeSerial(io, node, from);
            // ✅ FIX (11 nov 2026, demande Paul — pertes de fluidité) — preuve 11:10:41→42 : la sonde partait ~1 s
            // après l'ouverture du RFCOMM (lien pas encore stabilisé après un deep link / une Activity recréée) et
            // était déclarée « illisible », ce qui déclenchait le repli (2e RFCOMM). Pour une MAC cible, on laisse
            // le lien se stabiliser et on retente une fois avant de conclure.
            if ((cibleBt || estCleRegistreConnu(transportKey)) && (serial == null || serial.trim().isEmpty())) {
                try { Thread.sleep(2500); } catch (InterruptedException ignoredSl) { Thread.currentThread().interrupt(); }
                if (safeIsOpen(io)) serial = probeSerial(io, node, from);
                try { LogBus.api(node, "[BT-RECHERCHE] 2e sonde après stabilisation du lien : "
                    + ((serial == null || serial.trim().isEmpty()) ? "toujours illisible" : "série lue")); } catch (Exception ignoredLb) {}
            }
            // ✅ 1er déc. 2026 (demande Paul) — preuve BD : 69 recherches « sans MAC cible », une seule sonde (#80, ~250 ms
            // utiles) puis lien fermé ; 2 succès sur 69. Configure, lui, envoie d'abord GetMachineStatus + DeliveryStatus
            // (échecs ignorés) puis le #80 (750 ms). Ici, pour un transport BT qui ne répond pas à la 1re sonde (et qui
            // n'a pas déjà eu son repli ci-dessus), on laisse le lien se stabiliser et on retente 2 fois avec la séquence
            // de Configure avant de conclure « n'est pas un registre ». USB/TCP et le chemin MAC cible : inchangés.
            if (!(cibleBt || estCleRegistreConnu(transportKey)) && transportKey.startsWith("BT:")
                    && (serial == null || serial.trim().isEmpty())) {
                for (int reessai = 1; reessai <= 2 && (serial == null || serial.trim().isEmpty()); reessai++) {
                    try { Thread.sleep(1500); } catch (InterruptedException ignoredSl2) { Thread.currentThread().interrupt(); break; }
                    if (!safeIsOpen(io)) break;
                    serial = probeSerial(io, node, from, true);
                    try { LogBus.api(node, "[BT-RECHERCHE] sonde de réessai " + reessai + "/2 (séquence Configure) : "
                        + ((serial == null || serial.trim().isEmpty()) ? "toujours illisible" : "série lue")); } catch (Exception ignoredLb2) {}
                }
            }
            if (serial == null || serial.trim().isEmpty()) {
                attemptOutcome = "ouvert mais #série illisible (registre ne répond pas)";
                attemptsDetail.put(buildAttemptDetail(transportKey, attemptOutcome, null));
                traceRechercheBt(node, transportKey, attemptOutcome);
                // ✅ AJOUTÉ (14 oct 2026, demande Paul) — un transport BT qui ne répond à aucune
                // lecture LCP n'est pas un registre : fermé, il ne peut plus être réutilisé
                // (migration de session, "transport actif") ni recevoir d'autres octets LCP.
                fermerBtNonRegistre(transportKey, node, btMacCible);
                continue;
            }
            serial = serial.trim();

            if (hasSerial && !serialId.trim().equalsIgnoreCase(serial)) {
                attemptOutcome = "#série trouvé (" + serial + ") ne correspond pas à celui attendu (" + serialId.trim() + ")";
                attemptsDetail.put(buildAttemptDetail(transportKey, attemptOutcome, serial));
                traceRechercheBt(node, transportKey, attemptOutcome);
                continue;
            }

            attemptOutcome = "✓ trouvé — #série=" + serial;
            attemptsDetail.put(buildAttemptDetail(transportKey, attemptOutcome, serial));
            traceRechercheBt(node, transportKey, attemptOutcome);

            DeliveryController dc = null;
            try { dc = sessions.getOrCreate(transportKey, node, from, io); } catch (Exception ignored) {}
            try { if (dc != null) dc.api_connectLcp(); } catch (Exception ignored) {}

            JSONObject snap = null;
            try {
                ApiResult tick = (dc != null) ? dc.api_tickSnapshot() : null;
                snap = (tick != null) ? tick.data : null;
            } catch (Exception ignored) {}

            double net = 0.0, gross = 0.0;
            int delCode = 0;
            String statusText = "?";
            try {
                if (snap != null) {
                    net = snap.optDouble("net", 0.0);
                    gross = snap.optDouble("gross", 0.0);
                    delCode = snap.optInt("delCode", 0);
                    statusText = snap.optString("statut", null);
                    if (statusText == null || statusText.trim().isEmpty()) statusText = snap.optString("status", null);
                    if (statusText == null || statusText.trim().isEmpty()) statusText = snap.optString("state", "?");
                }
            } catch (Exception ignored) {}

           try { emitRegisterState(node, from, serial, transportKey, snap, false); } catch (Exception ignored) {}

            // ✅ Registre trouvé dans la boucle — retourner directement
            JSONObject d = new JSONObject();
            safePut(d, "node",         node);
            safePut(d, "from",         from);
            safePut(d, "serial",       serial);
            safePut(d, "serialId",     serial);
            safePut(d, "transportKey", transportKey);
            safePut(d, "activeKey",    MediaTransportManager.getActiveKeyStatic());
            safePut(d, "media",        mediaLabelFromKey(transportKey));
            safePut(d, "status",       statusText);
            safePut(d, "statut",       statusText);
            safePut(d, "delCode",      delCode);
            safePut(d, "net",          net);
            safePut(d, "gross",        gross);
            safePut(d, "ui",           "UPSERT_TAB");
            safePut(d, "attemptsDetail", attemptsDetail);
            return ApiResult.ok("Registre trouvé sur " + mediaLabelFromKey(transportKey).toUpperCase(Locale.ROOT), d);
        }

        // ✅ Dernier essai — retourner ce qui est connecté même si serial ne correspond pas
        // ✅ 14 oct 2026 : jamais pour un deep link à MAC cible — ce "dernier essai" sonde le transport
        // "actif" quel qu'il soit (autre appareil, imprimante) : exactement ce qu'on veut éviter.
        String activeKey = MediaTransportManager.getActiveKeyStatic();
        if (!cibleBt && activeKey != null && mediaMgr != null) {
            try {
                TransportIo activeIo = mediaMgr.getByKey(activeKey);
                if (activeIo != null && safeIsOpen(activeIo)) {
                    String foundSerial = probeSerial(activeIo, node, from);
                    if (foundSerial != null && !foundSerial.trim().isEmpty()) {
                        DeliveryController activeDc = sessions.getOrCreate(activeKey, node, from, activeIo);
                        if (activeDc != null) activeDc.api_connectLcp();
                        JSONObject d2 = new JSONObject();
                        safePut(d2, "node",            node);
                        safePut(d2, "from",            from);
                        safePut(d2, "serial",          foundSerial.trim());
                        safePut(d2, "serialId",        foundSerial.trim());
                        safePut(d2, "transportKey",    activeKey);
                        safePut(d2, "activeKey",       activeKey);
                        safePut(d2, "media",           mediaLabelFromKey(activeKey));
                        safePut(d2, "serial_mismatch", hasSerial && !serialId.trim().equalsIgnoreCase(foundSerial.trim()) ? 1 : 0);
                        safePut(d2, "expected_serial", hasSerial ? serialId.trim() : null);
                        safePut(d2, "ui",              "UPSERT_TAB");
                        safePut(d2, "attemptsDetail",  attemptsDetail);
                        String msg2 = (hasSerial && !serialId.trim().equalsIgnoreCase(foundSerial.trim()))
                                ? "Registre trouvé mais serial différent — attendu=" + serialId + " réel=" + foundSerial
                                : "Registre trouvé sur " + mediaLabelFromKey(activeKey).toUpperCase(Locale.ROOT);
                        return (hasSerial && !serialId.trim().equalsIgnoreCase(foundSerial.trim()))
                                ? ApiResult.fail(msg2, "ERR_SERIAL_MISMATCH", d2)
                                : ApiResult.ok(msg2, d2);
                    }
                }
            } catch (Exception ignored) {}
        }

        try { LogBus.api(node, "[BT-RECHERCHE] échec — registre non trouvé"
            + (cibleBt ? " sur la MAC cible " + btMacCible.trim() : "") + " (essayés=" + tried + ")"); } catch (Exception ignoredLog) {}
        JSONObject dn = new JSONObject();
        safePut(dn, "node",          node);
        safePut(dn, "from",          from);
        if (hasSerial) safePut(dn, "serialId", serialId.trim());
        if (hasNode)   safePut(dn, "lcrnode",  node);
        safePut(dn, "scanSuggested", true);
        safePut(dn, "scanEndpoint",  "/v1/register/scan-auto");
        // ✅ AJOUTÉ (17 nov 2026) — détection purement automatique (ni MAC cible, ni #série, ni node fournis) : seul le
        // node 250 a été sondé. On prévient l'écran, qui PROPOSE (sans rien lancer) de chercher sur les autres nodes.
        if (!cibleBt && !hasSerial && !hasNode) {
            try {
                LogBus.api(node, "[BT-RECHERCHE] aucun registre au node " + node + " — recherche sur les autres nodes PROPOSÉE à l'utilisateur (non lancée) — transports essayés=" + tried);
                safePut(dn, "rechercheSuggeree", true);
                RechercheSuggereeListener l = rechercheListener;
                if (l != null) l.onRechercheSuggeree(new ArrayList<>(tried));
            } catch (Throwable ignoredSug) {}
        }
        safePut(dn, "tried",         new JSONArray(tried));
        safePut(dn, "attemptsDetail", attemptsDetail);
        return ApiResult.fail("Registre non trouvé sur BT ou USB", "ERR_REGISTER_NOT_FOUND", dn);
    }

    // ✅ FIX (4 août 2026, demande Paul) — construit une entrée de détail
    // pour UNE tentative de connexion sur UN transport, utilisée pour donner
    // à l'écran Diagnostic une vraie visibilité par transport au lieu d'un
    // message opaque "Recherche... (1/3)".
    // ✅ AJOUTÉ (14 oct 2026, demande Paul — visibilité Support) — une ligne par
    // candidat essayé : jusqu'ici ce détail n'existait que dans le dialogue Diagnostic
    // (écran), jamais dans Support/logcat.
    private void traceRechercheBt(int node, String transportKey, String outcome) {
        try { LogBus.api(node, "[BT-RECHERCHE] " + transportKey + " → " + outcome); } catch (Exception ignored) {}
    }

    // ✅ AJOUTÉ (14 oct 2026, demande Paul) — ferme un transport BT ouvert qui n'a répondu à
    // aucune lecture LCP. Jamais : la MAC cible du deep link, un transport qu'une session
    // vivante utilise, ni un transport sur lequel une livraison tourne.
    /** Vrai si cette clé de transport est celle d'un registre déjà connu de l'appli (même si sa session est morte). */
    private boolean estCleRegistreConnu(String transportKey) {
        try {
            if (transportKey == null) return false;
            for (String[] known : sessions.listKnownRegisters()) {
                if (known != null && known.length >= 3 && transportKey.equalsIgnoreCase(known[2])) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private void fermerBtNonRegistre(String transportKey, int node, String btMacCible) {
        try {
            if (transportKey == null || !transportKey.startsWith("BT:") || mediaMgr == null) return;
            if (btMacCible != null && !btMacCible.trim().isEmpty()
                    && transportKey.equalsIgnoreCase(MediaTransportManager.btKey(btMacCible.trim()))) return;
            if (sessions.hasLiveSessionOn(transportKey) || sessions.hasRunningDeliveryOn(transportKey)) return;
            // ✅ FIX (11 nov 2026, demande Paul — écran blanc) — preuve 13:18:57→58 : au démarrage de l'Activity, la
            // reconnexion auto « sans MAC » sondait le BT du VRAI registre (session connue mais momentanément morte),
            // la lecture du série échouait (lien pas encore prêt) et on FERMAIT ce lien → plus aucun lien, écran blanc.
            // Un transport appartenant à un registre déjà connu n'est jamais fermé comme « pas un registre ».
            if (estCleRegistreConnu(transportKey)) {
                LogBus.api(node, "[BT-RECHERCHE] " + transportKey + " — sonde sans réponse mais c'est le transport d'un registre connu : NON fermé");
                return;
            }
            mediaMgr.onBtDisconnected(transportKey.substring(3), "aucun registre ne répond (sonde LCP)");
            LogBus.api(node, "[BT-RECHERCHE] " + transportKey + " fermé — n'est pas un registre (aucune réponse LCP)");
        } catch (Exception ignored) {}
    }

    // ✅ AJOUTÉ (14 oct 2026, demande Paul — "aller chercher ce mac et rien d'autre") — liste de
    // candidats pour un deep link qui fournit btmac : uniquement cette MAC. Aucun USB, aucun TCP,
    // aucun autre BT (donc aucune sonde LCP envoyée à un autre appareil, imprimante comprise).
    private ArrayList<String> listCandidateTransportKeysForBtCible(String btMac, int node) {
        lastCandidateBuildFailures.clear();
        ArrayList<String> keys = new ArrayList<>();
        final String key = MediaTransportManager.btKey(btMac);
        try {
            TransportIo io = (mediaMgr != null) ? mediaMgr.getByKey(key) : null;
            if (io == null || !safeIsOpen(io)) {
                ApiResult r = api_btActivateMac(btMac, node);
                io = (mediaMgr != null) ? mediaMgr.getByKey(key) : null;
                if (io == null || !safeIsOpen(io)) {
                    lastCandidateBuildFailures.add(buildAttemptDetail(key,
                        "connexion à la MAC cible impossible : " + (r != null ? r.msg : "raison inconnue"), null));
                }
            }
            if (io != null && safeIsOpen(io)) keys.add(key);
        } catch (Exception e) {
            lastCandidateBuildFailures.add(buildAttemptDetail(key, "erreur : " + e.getMessage(), null));
        }
        return keys;
    }

    private JSONObject buildAttemptDetail(String transportKey, String outcome, String serialFound) {
        JSONObject o = new JSONObject();
        safePut(o, "transportKey", transportKey);
        safePut(o, "media", mediaLabelFromKey(transportKey));
        safePut(o, "outcome", outcome);
        if (serialFound != null) safePut(o, "serialFound", serialFound);
        return o;
    }
    
    // ✅ FIX (4 août 2026, demande Paul — "il doit y avoir qu'un seul endroit
    // pour initier la connexion... usb est présent cherche le registre si pas
    // présent cherche sur BT, si pas présent cherche sur tcp") — ordre
    // ENTIÈREMENT réécrit. Avant ce fix : transport déjà actif, puis BT,
    // puis TCP, puis USB EN DERNIER — l'inverse exact de la priorité
    // demandée. USB est maintenant essayé en premier (après le transport
    // déjà actif, gardé comme chemin rapide légitime), puis BT, puis TCP.
    // La boucle appelante (api_registerConnectAutoLocked) respecte déjà
    // l'ordre de cette liste et retourne dès le premier succès — remettre
    // l'ordre dans le bon sens ici suffit à obtenir la recherche séquentielle
    // demandée, sans toucher à la boucle elle-même.
    // ✅ FIX (4 août 2026, demande Paul — capture d'écran montrant Diagnostic
    // qui n'affichait QUE "bt" dans son détail, aucune ligne USB, alors que
    // "USB détecté" venait tout juste d'être annoncé) — listCandidateTransport
    // KeysForAutoConnect() peut échouer SILENCIEUSEMENT à ajouter USB/BT/TCP
    // aux candidats (ex. api_openPingUsb() échoue pour une raison quelconque)
    // — dans ce cas, ce transport n'apparaît JAMAIS dans la boucle principale
    // de api_registerConnectAutoLocked(), donc jamais dans attemptsDetail non
    // plus. Ce champ capture la VRAIE raison de cet échec de construction de
    // liste, pour que Diagnostic puisse quand même l'afficher.
    private final java.util.List<JSONObject> lastCandidateBuildFailures =
        new java.util.concurrent.CopyOnWriteArrayList<>();

    private ArrayList<String> listCandidateTransportKeysForAutoConnect() {
        lastCandidateBuildFailures.clear();
        ArrayList<String> keys = new ArrayList<>();
        // ✅ CORRIGÉ (9 sept 2026, demande Paul — "on doit absolument
        // valider le transport avant d'envoyer... si on reste avec BT on
        // sait qu'il n'y a pas de trouble sauf que dans le réel il peut
        // avoir usb et bt qui cohabite") — trouvé, avec certitude :
        // getActiveKeyStatic() est un pointeur STATIQUE qui peut encore
        // pointer vers un transport BT d'une tentative précédente (même
        // ratée) — ajouté ici en PREMIER, avant l'USB, malgré le
        // commentaire de l'étape 2 ci-dessous qui dit vouloir l'USB en
        // priorité. Vérifie maintenant D'ABORD si l'USB est réellement
        // ouvert — si oui, il passe en premier peu importe ce que le
        // pointeur "actif" prétend. Le raccourci "transport déjà actif"
        // ne s'applique plus que si ce n'est PAS un cas où l'USB est
        // disponible mais différent du pointeur actif.
        boolean usbReellementOuvertDejaVerifie = false;
        try {
            String usbKeyVerif = MediaTransportManager.KEY_USB;
            TransportIo usbIoVerif = (mediaMgr != null) ? mediaMgr.getByKey(usbKeyVerif) : null;
            usbReellementOuvertDejaVerifie = (usbIoVerif != null && safeIsOpen(usbIoVerif));
        } catch (Exception ignored) {}

        // 1) Transport déjà actif — chemin rapide légitime, pas de round-trip
        // inutile s'il est déjà ouvert et prêt. SAUTÉ si l'USB est réellement
        // ouvert et que le pointeur actif pointe ailleurs (BT/TCP) — l'USB a
        // la vraie priorité dans ce cas, pas un pointeur potentiellement périmé.
        try {
            String activeKey = MediaTransportManager.getActiveKeyStatic();
            if (activeKey != null && !activeKey.trim().isEmpty()
                    && !(usbReellementOuvertDejaVerifie && !activeKey.trim().equals(MediaTransportManager.KEY_USB))) {
                String k = activeKey.trim();
                TransportIo io = (mediaMgr != null) ? mediaMgr.getByKey(k) : null;
                if (io != null && safeIsOpen(io)) keys.add(k);
            }
        } catch (Exception ignored) {}
        // 2) USB — priorité demandée en premier.
        try {
            String usbKey = MediaTransportManager.KEY_USB;
            TransportIo usbIo = (mediaMgr != null) ? mediaMgr.getByKey(usbKey) : null;
            if (usbIo == null || !safeIsOpen(usbIo)) {
                ApiResult pingRes = null;
                try { pingRes = api_openPingUsb(); } catch (Exception ignored2) {}
                usbIo = (mediaMgr != null) ? mediaMgr.getByKey(usbKey) : null;
                if ((usbIo == null || !safeIsOpen(usbIo))) {
                    JSONObject f = buildAttemptDetail(usbKey,
                        "jamais essayé dans la recherche — échec avant même la sonde : "
                            + (pingRes != null ? pingRes.msg : "raison inconnue"), null);
                    lastCandidateBuildFailures.add(f);
                }
            }
            if (usbIo != null && safeIsOpen(usbIo) && !keys.contains(usbKey)) keys.add(usbKey);
        } catch (Exception ignored) {}
        // 3) BT — seulement si USB n'a rien donné.
        try {
            boolean anyBtOpen = false;
            if (mediaMgr != null) {
                for (TransportSnapshot s : mediaMgr.listSnapshots()) {
                    if (s == null || s.key == null || !s.key.startsWith("BT:")) continue;
                    TransportIo io = mediaMgr.getByKey(s.key);
                    if (io != null && safeIsOpen(io)) { anyBtOpen = true; break; }
                }
            }
            if (!anyBtOpen) { try { api_btActivate(); } catch (Exception ignored2) {} }
            if (mediaMgr != null) {
                for (TransportSnapshot s : mediaMgr.listSnapshots()) {
                    if (s == null || s.key == null || !s.key.startsWith("BT:")) continue;
                    TransportIo io = mediaMgr.getByKey(s.key);
                    if (io != null && safeIsOpen(io) && !keys.contains(s.key)) keys.add(s.key);
                }
            }
        } catch (Exception ignored) {}
        // 4) TCP (N-Port) — en dernier, seulement si USB et BT n'ont rien donné.
        // Stratégie : IP(s) connue(s) d'abord (rapide, ~1-3s), scan complet du
        // sous-réseau seulement en filet de sécurité (~5-6s) si ça échoue.
        try {
            boolean anyTcpOpen = false;
            if (mediaMgr != null) {
                for (TransportSnapshot s : mediaMgr.listSnapshots()) {
                    if (s == null || s.key == null || !s.key.toUpperCase(Locale.ROOT).startsWith("TCP:")) continue;
                    TransportIo io = mediaMgr.getByKey(s.key);
                    if (io != null && safeIsOpen(io)) { anyTcpOpen = true; break; }
                }
            }
            if (!anyTcpOpen) { try { autoConnectTcp(); } catch (Exception ignored2) {} }
            if (mediaMgr != null) {
                for (TransportSnapshot s : mediaMgr.listSnapshots()) {
                    if (s == null || s.key == null || !s.key.toUpperCase(Locale.ROOT).startsWith("TCP:")) continue;
                    TransportIo io = mediaMgr.getByKey(s.key);
                    if (io != null && safeIsOpen(io) && !keys.contains(s.key)) keys.add(s.key);
                }
            }
        } catch (Exception ignored) {}
        return keys;
    }

    private static boolean safeIsOpen(TransportIo io) {
        try { return (io != null && io.isOpen()); } catch (Exception ignored) { return false; }
    }

    // ✅ Label média pour les réponses JSON — reconnaît maintenant TCP (N-Port)
    // en plus de BT/USB. Avant ce correctif, un registre TCP était étiqueté
    // "usb" par erreur (fallback par défaut de l'ancien code).
    private static String mediaLabelFromKey(String transportKey) {
        if (transportKey == null) return "usb";
        String k = transportKey.toUpperCase(Locale.ROOT);
        if (k.startsWith("BT:")) return "bt";
        if (k.startsWith("TCP:")) return "tcp";
        return "usb";
    }

    // ✅ Auto-connexion TCP (N-Port) — appelée uniquement si aucun TCP n'est
    // déjà ouvert. Deux phases :
    //   1) IP(s) déjà connues (KnownTcpDeviceStore, triées plus-récent-d'abord,
    //      max 3 essais) — rapide, couvre le cas normal (IP stable).
    //   2) Scan complet du sous-réseau (filet de sécurité) — seulement si la
    //      phase 1 échoue (IP changée, nouveau N-Port jamais vu, etc.).
    private void autoConnectTcp() {
        if (appCtx == null || mediaMgr == null) return;
        try {
            com.pa.lcr.lcp.api.WifiRegisterScanController ctl =
                    new com.pa.lcr.lcp.api.WifiRegisterScanController(appCtx, mediaMgr);

            org.json.JSONArray known = null;
            try { known = ctl.getKnownStore().listKnown(); } catch (Exception ignored) {}

            if (known != null) {
                int tried = 0;
                for (int i = 0; i < known.length() && tried < 3; i++) {
                    try {
                        org.json.JSONObject o = known.getJSONObject(i);
                        String ip = o.getString("ip");
                        int port = o.getInt("port");
                        tried++;
                        ApiResult r = ctl.connectManual(ip, port);
                        if (r != null && r.code == 1) return; // succès — pas besoin du scan complet
                    } catch (Exception ignored) {}
                }
            }

            // Filet de sécurité : scan complet (~5-6s), seulement si aucune IP connue n'a répondu
            try { ctl.scanSubnet(com.pa.lcr.lcp.api.WifiRegisterScanController.DEFAULT_RAW_PORT); } catch (Exception ignored) {}
        } catch (Exception ignored) {}
    }

    private static void safePut(JSONObject o, String k, Object v) {
        try { if (o != null) o.put(k, v != null ? v : JSONObject.NULL); } catch (Exception ignored) {}
    }

    // =========================
    // USB global
    // =========================
    @Override
    public ApiResult api_scanUsb() {
        try {
            int n = (usbManager != null) ? usbManager.getDeviceList().size() : 0;
            JSONObject d = new JSONObject();
            d.put("usb_devices", n);
            return (n > 0)
                    ? ApiResult.ok("Scan USB: 1 - Registre détecté (USB device présent)", d)
                    : ApiResult.fail("Scan USB: 0 - Aucun périphérique USB détecté.", "ERR_MEDIA_NOT_PRESENT", d);
        } catch (Exception e) {
            return ApiResult.fail("Scan USB: 0 - Failed", "ERR_MEDIA_NOT_PRESENT");
        }
    }

    @Override
    public ApiResult api_openPingUsb() {
        try {
            UsbSerialPort existing = UsbSession.getPort();
            if (existing != null) {
                // ✅ FIX CRITIQUE (5 août 2026, demande Paul — capture d'écran
                // montrant "Open/Ping USB: 1 - USB prêt (port ouvert)" ET
                // pourtant compté comme "jamais essayé dans la recherche") —
                // trouvé : ce chemin retournait succès en se basant UNIQUEMENT
                // sur UsbSession (un simple holder statique), sans jamais
                // vérifier/resynchroniser MediaTransportManager — le registre
                // que TOUT le reste du code utilise réellement (getByKey,
                // activateExclusive, GuardedTransportIo). Si le handle de
                // MediaTransportManager pour USB se réinitialise pour une
                // autre raison (ex. probe BT, cleanup, changement de
                // génération) alors que UsbSession garde encore le port brut,
                // ce chemin déclarait "succès" tout en laissant
                // MediaTransportManager désynchronisé — exactement le
                // scénario du "USB fonctionnait à l'instant, puis FieldService
                // dit USB non prêt". Ici : on s'assure activement que
                // MediaTransportManager reflète bien ce port AVANT de
                // retourner succès.
                try {
                    if (mediaMgr != null) {
                        TransportIo mtmIo = mediaMgr.getByKey(MediaTransportManager.KEY_USB);
                        if (mtmIo == null || !safeIsOpen(mtmIo)) {
                            UsbDevice dev = UsbSession.getDevice();
                            mediaMgr.onUsbReady(dev, existing, "resync depuis UsbSession (api_openPingUsb)");
                            android.util.Log.w("MultiRegisterApiFacadeImpl",
                                "api_openPingUsb: MediaTransportManager désynchronisé de UsbSession — resynchronisé");
                        }
                    }
                } catch (Exception resyncEx) {
                    com.pa.lcr.lcp.log.LogBus.err(-1, "MultiRegisterApiFacadeImpl.api_openPingUsb.resync", resyncEx);
                }
                JSONObject d = new JSONObject();
                d.put("usb_ready", 1);
                return ApiResult.ok("Open/Ping USB: 1 - USB prêt (port ouvert)", d);
            }
            if (usbManager == null) return ApiResult.fail("Open/Ping USB: 0 - USB manager null.", "ERR_USB_OPEN_FAILED");
            Map<String, UsbDevice> devs = usbManager.getDeviceList();
            if (devs == null || devs.isEmpty()) {
                JSONObject d = new JSONObject();
                d.put("usb_devices", 0);
                return ApiResult.fail("Open/Ping USB: 0 - Aucun périphérique USB détecté.", "ERR_MEDIA_NOT_PRESENT", d);
            }
            Iterator<UsbDevice> it = devs.values().iterator();
            UsbDevice dev = it.hasNext() ? it.next() : null;
            if (dev == null) return ApiResult.fail("Open/Ping USB: 0 - Aucun périphérique USB détecté.", "ERR_MEDIA_NOT_PRESENT");
            if (!usbManager.hasPermission(dev)) {
                JSONObject d = new JSONObject();
                d.put("vid", dev.getVendorId());
                d.put("pid", dev.getProductId());
                d.put("deviceName", dev.getDeviceName());
                // ✅ FIX (4 août 2026, demande Paul — "USB arrive de deeplink,
                // le média est off, Configure dit média pas disponible, TROUVE
                // LE TROU") — trouvé : avant ce fix, cette méthode se contentait
                // de CONSTATER l'absence de permission USB et échouait,
                // silencieusement pour l'appelant auto-connect
                // (listCandidateTransportKeysForAutoConnect ignore le résultat
                // de retour). Aucune re-demande de permission n'était
                // déclenchée. Scénario exact : câble USB déjà branché avant que
                // l'app (re)démarre, ou permission jamais accordée — dans ce
                // cas, UsbReceiver.handleAttach() (qui demande la permission)
                // ne se redéclenche JAMAIS, puisque ACTION_USB_DEVICE_ATTACHED
                // ne refire pas pour un appareil déjà branché. Résultat :
                // aucun chemin du code ne redemandait jamais la permission tant
                // que le câble n'était pas physiquement débranché/rebranché.
                // Ici : demande la permission activement (même flux que
                // UsbReceiver.handleAttach(), compat Android 9-15) — le
                // dialogue système apparaîtra, et une fois accordée,
                // l'utilisateur (ou un prochain scan auto) pourra réessayer.
                // Aussi élevé vers LogBus/Support — avant ce fix, ce cas précis
                // n'était visible NULLE PART, ni logcat ni Support.
                try {
                    int flags;
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT
                              | android.app.PendingIntent.FLAG_MUTABLE
                              | android.app.PendingIntent.FLAG_ALLOW_UNSAFE_IMPLICIT_INTENT;
                    } else {
                        flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT
                              | android.app.PendingIntent.FLAG_MUTABLE;
                    }
                    Intent permIntent = new Intent(UsbReceiver.ACTION_USB_PERMISSION);
                    permIntent.setPackage(appCtx.getPackageName());
                    android.app.PendingIntent pi = android.app.PendingIntent.getBroadcast(
                        appCtx, 0, permIntent, flags);
                    usbManager.requestPermission(dev, pi);
                    com.pa.lcr.lcp.log.LogBus.api(-1, "[USB-PERMISSION] Permission manquante pour vid="
                        + dev.getVendorId() + " pid=" + dev.getProductId() + " — redemandée activement "
                        + "(dialogue système attendu). Cause probable : câble déjà branché avant "
                        + "(re)démarrage de l'app, ou permission jamais accordée.");
                } catch (Exception permEx) {
                    com.pa.lcr.lcp.log.LogBus.err(-1,
                        "MultiRegisterApiFacadeImpl.api_openPingUsb.requestPermission", permEx);
                }
                return ApiResult.fail("Open/Ping USB: 0 - Permission requise (redemandée — accepter le dialogue système).", "ERR_USB_PERMISSION_REQUIRED", d);
            }
            UsbSerialDriver driver = UsbSerialProber.getDefaultProber().probeDevice(dev);
            if (driver == null || driver.getPorts() == null || driver.getPorts().isEmpty()) {
                JSONObject d = new JSONObject();
                d.put("vid", dev.getVendorId());
                d.put("pid", dev.getProductId());
                return ApiResult.fail("Open/Ping USB: 0 - Driver USB série introuvable.", "ERR_USB_DRIVER_NOT_FOUND", d);
            }
            UsbDeviceConnection conn = usbManager.openDevice(dev);
            if (conn == null) {
                JSONObject d = new JSONObject();
                d.put("vid", dev.getVendorId());
                d.put("pid", dev.getProductId());
                return ApiResult.fail("Open/Ping USB: 0 - openDevice() a échoué (conn null).", "ERR_USB_OPEN_FAILED", d);
            }
            UsbSerialPort port = driver.getPorts().get(0);
            try {
                port.open(conn);
                port.setParameters(19200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
                UsbSession.set(dev, port);
                try { if (mediaMgr != null) mediaMgr.onUsbReady(dev, port, "USB ready (API open-ping)"); } catch (Exception ignored) {}
                try {
                    Intent ready = new Intent(UsbReceiver.ACTION_USB_READY);
                    ready.setPackage(appCtx.getPackageName());
                    appCtx.sendBroadcast(ready);
                } catch (Exception ignored) {}
                JSONObject d = new JSONObject();
                d.put("usb_ready", 1);
                d.put("vid", dev.getVendorId());
                d.put("pid", dev.getProductId());
                d.put("deviceName", dev.getDeviceName());
                return ApiResult.ok("Open/Ping USB: 1 - USB prêt (port ouvert)", d);
            } catch (Exception openEx) {
                try { port.close(); } catch (Exception ignored) {}
                try { conn.close(); } catch (Exception ignored) {}
                JSONObject d = new JSONObject();
                d.put("detail", (openEx.getMessage() != null) ? openEx.getMessage() : openEx.getClass().getSimpleName());
                return ApiResult.fail("Open/Ping USB: 0 - Échec ouverture port.", "ERR_USB_OPEN_FAILED", d);
            }
        } catch (Exception e) {
            JSONObject d = new JSONObject();
            try { d.put("detail", (e.getMessage() != null) ? e.getMessage() : e.getClass().getSimpleName()); } catch (Exception ignored) {}
            return ApiResult.fail("Open/Ping USB: 0 - Failed", "ERR_USB_OPEN_FAILED", d);
        }
    }

    // =========================
    // Option 3: Média OFF gate
    // =========================
    private static final int MASK_DELIVERY_ACTIVE = 0x0008;

    private static final class MediaCtx {
        final String media;
        final String transportKey;
        final boolean mediaReady;
        final DeliveryController dc;
        final boolean deliveryActiveCache;
        MediaCtx(String media, String transportKey, boolean mediaReady, DeliveryController dc, boolean deliveryActiveCache) {
            this.media = media; this.transportKey = transportKey;
            this.mediaReady = mediaReady; this.dc = dc;
            this.deliveryActiveCache = deliveryActiveCache;
        }
    }

    private MediaCtx resolveMediaCtx(String media, String btMac, int node, int from) {
        String m = (media == null) ? "usb" : media.trim().toLowerCase(Locale.ROOT);
        if (m.isEmpty()) m = "usb";
        String tk;
        TransportIo io = null;
        boolean ready = false;
        DeliveryController dc = null;
        try {
            if ("bt".equals(m) || "bluetooth".equals(m)) {
                String key = resolveBtKeyOrActive(btMac);
                if (key == null) { tk = "BT:"; io = null; }
                else { tk = key; io = (mediaMgr != null) ? mediaMgr.getByKey(tk) : null; }
            } else {
                tk = MediaTransportManager.KEY_USB;
                io = (mediaMgr != null) ? mediaMgr.getByKey(tk) : null;
            }
        } catch (Exception e) {
            tk = ("bt".equals(m) || "bluetooth".equals(m))
                    ? MediaTransportManager.btKey((btMac == null) ? "" : btMac.trim())
                    : MediaTransportManager.KEY_USB;
        }
        try { ready = (io != null && io.isOpen()); } catch (Exception ignored) {}
        if (ready) { try { dc = sessions.getOrCreate(tk, node, from, io); } catch (Exception ignored) {} }
        if (dc == null) { try { dc = sessions.getController(tk, node); } catch (Exception ignored) {} }
        boolean delActiveCache = false;
        try {
            if (dc != null) {
                ApiResult r = dc.api_tickSnapshot();
                JSONObject d = (r != null) ? r.data : null;
                int delCode = (d != null) ? d.optInt("delCode", 0) : 0;
                delActiveCache = (delCode & MASK_DELIVERY_ACTIVE) != 0;
            }
        } catch (Exception ignored) {}
        return new MediaCtx(m, tk, ready, dc, delActiveCache);
    }

    private void persistApiMediaStatusOff(int node, String transportKey, String origin, String detail) {
        try {
            DeliveryLogStore store = sessions.getStore();
            if (store == null) return;
            String serial = sessions.getExpectedSerial(node);
            if (serial == null || serial.trim().isEmpty()) serial = "__API__";
            String ticketKey = "TAB-" + (node & 0xFF);
            JSONObject data = new JSONObject();
            data.put("event_type", "TAB_MEDIA_STATUS");
            data.put("state", "OFF");
            data.put("media", (transportKey != null && transportKey.toUpperCase(Locale.ROOT).startsWith("BT:")) ? "BT" : "USB");
            data.put("transport_key", transportKey);
            data.put("node", (node & 0xFF));
            data.put("origin", origin != null ? origin : "-");
            data.put("detail", detail != null ? detail : "-");
            data.put("ts_ms", System.currentTimeMillis());
            store.upsertSummaryAsync(serial, ticketKey, null, "TAB_OFF", DeliveryLogStore.SOURCE_API, null, null, null);
            final String sFinal = serial;
            store.openAttemptAsync(sFinal, ticketKey, DeliveryLogStore.SOURCE_API, null, attemptId -> {
                store.addEventAsync(attemptId, DeliveryLogStore.LEVEL_INFO, "TAB_MEDIA_STATUS", "API reports media OFF", data.toString());
                store.closeAttemptAsync(attemptId, "DONE", data.toString(), null);
            });
        } catch (Exception ignored) {}
    }

    private ApiResult option3_startGate(MediaCtx mc, int node, String opName) {
        try {
            JSONObject d = new JSONObject();
            d.put("media", mc.media);
            d.put("transportKey", mc.transportKey);
            d.put("connected", mc.mediaReady ? 1 : 0);
            d.put("deliveryActive_cache", mc.deliveryActiveCache ? 1 : 0);
            if (!mc.mediaReady) {
                if (!mc.deliveryActiveCache) {
                    String msg = opName + ": 0 - MEDIA OFF (delivery inactive)";
                    LogBus.api(node, msg);
                    persistApiMediaStatusOff(node, mc.transportKey, "API_START_BLOCKED", msg);
                    return ApiResult.fail(opName + ": 0 - Média OFF / not ready (START bloqué)", "ERR_MEDIA_NOT_READY", d);
                }
                String msg = opName + ": 1 - RECOVER (media OFF, delivery active)";
                LogBus.api(node, msg);
                d.put("mode", "RECOVER");
                d.put("pendingReconnect", 1);
                persistApiMediaStatusOff(node, mc.transportKey, "API_RECOVER", msg);
                return ApiResult.ok(opName + ": 1 - RECOVER (media OFF, livraison en cours)", d);
            }
            return null;
        } catch (Exception ignored) { return null; }
    }

    private static int normNode(Integer n) {
        if (n == null) return 250;
        int v = n;
        if (v < 1 || v > 250) return 250;
        return v;
    }

    private static int normFrom(Integer f) {
        if (f == null) return 255;
        int v = f;
        if (v < 0 || v > 255) return 255;
        return v;
    }

    private void notifyNodeSeenFull(int node, int from, String serial, String transportKey) {
        try {
            Intent i = new Intent(ACTION_NODE_SEEN);
            i.setPackage(appCtx.getPackageName());
            i.putExtra("node", node);
            i.putExtra("from", from);
            if (serial != null) i.putExtra("serial", serial);
            if (transportKey != null) i.putExtra("transport", transportKey);
            appCtx.sendBroadcast(i);
        } catch (Exception ignored) {}
    }

    private void emitRegisterState(int node, int from, String serialId, String transportKey,
                                   JSONObject snap, boolean alreadyConnected) {
        // ✅ AJOUTÉ (27 août 2026) — throttle du broadcast SEULEMENT, le
        // reste (peuplement de snap pour la réponse API elle-même) continue
        // de fonctionner normalement à chaque appel, peu importe le throttle.
        long now = System.currentTimeMillis();
        Long dernier = dernierEmitRegisterStateMs.get(node);
        if (dernier == null || (now - dernier) >= EMIT_REGISTER_STATE_THROTTLE_MS) {
            dernierEmitRegisterStateMs.put(node, now);
            notifyNodeSeenFull(node, from, serialId, transportKey);
        }
        if (snap == null) return;
        try {
            snap.put("serialId", serialId);
            snap.put("lcrnode", node);
            snap.put("transportKey", transportKey);
            snap.put("media", mediaLabelFromKey(transportKey));
            snap.put("alreadyConnected", alreadyConnected);
        } catch (Exception ignored) {}
    }

    private String probeSerial(TransportIo io, int nodeDec, int fromDec) {
        return probeSerial(io, nodeDec, fromDec, false);
    }

    /** avecReveil=true : même séquence que la sonde de Configure (état machine + état livraison, échecs ignorés, puis #80 en 750 ms). */
    private String probeSerial(TransportIo io, int nodeDec, int fromDec, boolean avecReveil) {
        // ✅ FIX (12 août 2026, demande Paul) — même garde que
        // probeRegisterReadable() côté UI : évite un LcpLink concurrent
        // si une session vit déjà pour ce transport+node.
        try {
            String tkExistant = (io != null) ? io.getKey() : null;
            if (tkExistant != null && !tkExistant.trim().isEmpty()) {
                DeliveryController dcExistant = sessions.getController(tkExistant, nodeDec);
                if (dcExistant != null && !dcExistant.isStopped()) {
                    for (String[] known : sessions.listKnownRegisters()) {
                        if (known == null || known.length < 3) continue;
                        if (String.valueOf(nodeDec).equals(known[0]) && tkExistant.equals(known[2])) {
                            return known[1];
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        try {
            LcpLink tmp = new LcpLink(io, nodeDec, fromDec, true);
            if (avecReveil) {
                try { tmp.opGetMachineStatus(); } catch (Exception ignoredRv1) {}
                try { tmp.opDeliveryStatus(450); } catch (Exception ignoredRv2) {}
            }
            byte[] b = tmp.opGetField(80, avecReveil ? 750 : 500);
            if (b == null || b.length == 0) return null;
            return new String(b, java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Exception ignored) { return null; }
    }

    // ✅ (4 août 2026, demande Paul) — garde générique avant tout
    // activateExclusive() déclenché par un appel API. Contrairement au garde
    // côté UI (MainActivity.isTransportSwitchSafe, qui compare node+#série
    // pour autoriser une bascule vers le même registre physique), la couche
    // API n'a souvent AUCUNE info de node/#série au moment de l'appel (ex.
    // api_btActivate() cherche n'importe quel appareil pairé). Donc ici :
    // plus strict — si une livraison tourne sur le transport actuellement
    // actif, on bloque TOUT changement de transport déclenché par l'API, peu
    // importe le nouveau transport visé. Un appelant externe (PCF, etc.) n'a
    // pas la visibilité qu'a un utilisateur dans l'app pour juger si c'est
    // sûr — mieux vaut refuser explicitement que courcircuiter en silence.
    private boolean isApiTransportSwitchSafe(String newTransportKey) {
        try {
            if (sessions == null || newTransportKey == null || newTransportKey.trim().isEmpty()) return true;
            String activeKeyBefore = MediaTransportManager.getActiveKeyStatic();
            if (activeKeyBefore == null || activeKeyBefore.equalsIgnoreCase(newTransportKey.trim())) return true;
            if (sessions.hasRunningDeliveryOn(activeKeyBefore)) {
                android.util.Log.w("MultiRegisterApiFacadeImpl", "isApiTransportSwitchSafe: BLOQUÉ — "
                    + "livraison active sur " + activeKeyBefore + ", refus de basculer vers "
                    + newTransportKey);
                return false;
            }
            return true;
        } catch (Exception e) {
            return true; // best-effort — ne jamais bloquer sur une erreur du garde lui-même
        }
    }

    private DeliveryController requireSession(Integer nodeDec, Integer fromDec) {
        int n = normNode(nodeDec);
        int f = normFrom(fromDec);
        // ✅ FIX (4 août 2026, demande Paul : "USB non prêt" alors que Configure
        // montre USB bien connecté) — cette méthode ne vérifiait QUE
        // UsbSession.getPort() (holder statique séparé dans com.pa.lcrdemo,
        // rempli uniquement par UsbReceiver), jamais MediaTransportManager — le
        // système que l'onglet Configure lit réellement pour afficher l'état
        // USB. Les deux pouvaient diverger (ex. UsbSession vidé pendant qu'un
        // switch BT survient, alors que le TransportHandle USB dans
        // MediaTransportManager restait READY), produisant un "USB non prêt"
        // trompeur malgré un port réellement ouvert. MediaTransportManager est
        // maintenant vérifié en premier (source de vérité, cohérente avec
        // Configure) ; UsbSession reste en repli pour compat descendante si
        // jamais un port USB existe par ce chemin legacy sans être encore
        // enregistré dans MediaTransportManager.
        TransportIo usbIo = (mediaMgr != null) ? mediaMgr.getByKey(MediaTransportManager.KEY_USB) : null;
        if (usbIo != null && usbIo.isOpen()) {
            DeliveryController dc = sessions.getOrCreate(MediaTransportManager.KEY_USB, n, f, usbIo);
            if (dc != null) {
                String serial = sessions.getExpectedSerial(n);
                try { emitRegisterState(n, f, serial, MediaTransportManager.KEY_USB, null, false); } catch (Exception ignored) {}
                return dc;
            }
        }

        UsbSerialPort port = UsbSession.getPort();
        if (port == null) return null;
        DeliveryController dc = sessions.getOrCreate(n, f, port);
        if (dc != null) {
            String serial = sessions.getExpectedSerial(n);
            try { emitRegisterState(n, f, serial, MediaTransportManager.KEY_USB, null, false); } catch (Exception ignored) {}
        }
        return dc;
    }

    private void recordJobId(ApiResult r, int node, int from) {
        recordJobId(r, node, from, null);
    }

    private void recordJobId(ApiResult r, int node, int from, String transportKey) {
        try {
            JSONObject j = r.toJson();
            JSONObject data = j.optJSONObject("data");
            if (data == null) return;
            String jobId = data.optString("jobId", "").trim();
            if (!jobId.isEmpty()) {
                jobToNode.put(jobId, node);
                jobToFrom.put(jobId, from);
                String tk = transportKey != null ? transportKey
                        : (mediaMgr != null ? MediaTransportManager.getActiveKeyStatic() : null);
                if (tk != null && !tk.trim().isEmpty()) jobToTransport.put(jobId, tk.trim());
            }
        } catch (Exception ignored) {}
    }

    private DeliveryController resolveJobController(String jobId, Integer nodeDec) {
        if (jobId == null || jobId.trim().isEmpty()) return null;

        Integer mappedNode = jobToNode.get(jobId);
        Integer mappedFrom = jobToFrom.get(jobId);
        String  mappedKey  = jobToTransport.get(jobId);

        int node = nodeDec != null ? normNode(nodeDec)
                : (mappedNode != null ? normNode(mappedNode) : lastNodeHint);
        int from = normFrom(mappedFrom != null ? mappedFrom : lastFromHint);

        // ✅ FIX CRITIQUE (12 août 2026, demande Paul — "pourquoi j'ai
        // l'impression dans le log que j'ai des lignes en double, en
        // triple") — trouvé en traçant deux threads séparés dans un vrai
        // log : cette méthode appelait getOrCreate() SANS CONDITION à
        // chaque appel, même si le même contrôleur avait déjà été trouvé
        // à peine 1-2 secondes plus tôt (le sondage pollJobUntilDone()
        // l'appelle en boucle tout au long de RUNNING_FLOWING). Corrigé :
        // vérifie d'abord si une vraie session existe déjà via
        // getController() (lecture seule, aucun effet de bord) — ne
        // tombe sur getOrCreate() que si aucune session n'a encore été
        // établie.
        if (mappedKey != null && !mappedKey.trim().isEmpty()) {
            try {
                DeliveryController dcExistant = sessions.getController(mappedKey, node);
                if (dcExistant != null && !dcExistant.isStopped()) return dcExistant;
            } catch (Exception ignored) {}
        }

        // ✅ 1) Transport du job (média-aware)
        if (mappedKey != null && !mappedKey.trim().isEmpty() && mediaMgr != null) {
            try {
                TransportIo io = mediaMgr.getByKey(mappedKey);
                if (io != null && io.isOpen()) {
                    DeliveryController dc = sessions.getOrCreate(mappedKey, node, from, io);
                    if (dc != null) return dc;
                }
            } catch (Exception ignored) {}
        }

        // ✅ 2) Fallback — transport actif
        try {
            String activeKey = MediaTransportManager.getActiveKeyStatic();
            if (activeKey != null && mediaMgr != null) {
                DeliveryController dcExistant2 = sessions.getController(activeKey, node);
                if (dcExistant2 != null && !dcExistant2.isStopped()) return dcExistant2;
                TransportIo io = mediaMgr.getByKey(activeKey);
                if (io != null && io.isOpen()) {
                    DeliveryController dc = sessions.getOrCreate(activeKey, node, from, io);
                    if (dc != null) return dc;
                }
            }
        } catch (Exception ignored) {}

        // ✅ 3) Dernier fallback USB
        return requireSession(node, from);
    }

    @Override public ApiResult api_connectLcp() { return api_connectLcp(null, null); }
    @Override public ApiResult api_deliveryAlignA() { return api_deliveryAlignA(null, null); }
    @Override public ApiResult api_deliveryStartC(int p, double v) { return api_deliveryStartC(null, null, p, v); }
    @Override public ApiResult api_deliveryJobGet(String jobId) { return api_deliveryJobGet(jobId, null); }
    @Override public ApiResult api_deliveryOneShotStart(String n, int p, double v, String c) { return api_deliveryOneShotStart(null, null, n, p, v, c); }
    @Override public ApiResult api_deliveryContinue(String jobId) { return api_deliveryContinue(jobId, null); }
    @Override public ApiResult api_deliveryTerminate(String jobId) { return api_deliveryTerminate(jobId, null); }
    @Override public ApiResult api_ticketReprintCurrent() { return api_ticketReprintCurrent(null, null); }

    @Override
    public ApiResult api_registerValidate(String numero_livraison, Integer expected_lcrnode_dec,
                                         String expected_serial_id, Integer expected_product_number, String expected_compartment) {
        return api_registerValidate(numero_livraison, expected_lcrnode_dec, null, expected_serial_id, expected_product_number, expected_compartment);
    }

    @Override
    public ApiResult api_connectLcp(Integer lcrnode_dec, Integer from_dec) {
        DeliveryController dc = requireSession(normNode(lcrnode_dec), normFrom(from_dec));
        if (dc == null) return ApiResult.fail("Connect LCP: 0 - USB non prêt.", "ERR_USB_PORT_NOT_READY");
        return dc.api_connectLcp();
    }

    @Override
    public ApiResult api_deliveryAlignA(Integer lcrnode_dec, Integer from_dec) {
        DeliveryController dc = requireSession(normNode(lcrnode_dec), normFrom(from_dec));
        if (dc == null) return ApiResult.fail("Align A: 0 - USB non prêt.", "ERR_USB_PORT_NOT_READY");
        return dc.api_deliveryAlignA();
    }

    @Override
    public ApiResult api_deliveryStartC(Integer lcrnode_dec, Integer from_dec, int product1to16, double presetNet) {
        return api_deliveryStartC(lcrnode_dec, from_dec, product1to16, presetNet, "usb", null);
    }

    public ApiResult api_deliveryStartC(Integer lcrnode_dec, Integer from_dec, int product1to16, double presetNet, String media, String bt_mac) {
        int node = normNode(lcrnode_dec); int from = normFrom(from_dec);
        MediaCtx mc = resolveMediaCtx(media, bt_mac, node, from);
        ApiResult gate = option3_startGate(mc, node, "Delivery C");
        if (gate != null) return gate;
        if (mc.dc == null) return ApiResult.fail("Delivery C: 0 - Controller introuvable", "NO_CONTROLLER");
        ApiResult r = mc.dc.api_deliveryStartC(product1to16, presetNet);
        recordJobId(r, node, from, mc.transportKey);
        return r;
    }

    @Override
    public ApiResult api_deliveryOneShotStart(Integer lcrnode_dec, Integer from_dec, String numero_livraison, int product1to16, double presetNetL, String compartment) {
        return api_deliveryOneShotStart(lcrnode_dec, from_dec, numero_livraison, product1to16, presetNetL, compartment, "usb", null);
    }

    public ApiResult api_deliveryOneShotStart(Integer lcrnode_dec, Integer from_dec, String numero_livraison, int product1to16, double presetNetL, String compartment, String media, String bt_mac) {
        int node = normNode(lcrnode_dec); int from = normFrom(from_dec);
        MediaCtx mc = resolveMediaCtx(media, bt_mac, node, from);
        ApiResult gate = option3_startGate(mc, node, "OneShot");
        if (gate != null) return gate;
        if (mc.dc == null) return ApiResult.fail("OneShot: 0 - Controller introuvable", "NO_CONTROLLER");
        ApiResult r = mc.dc.api_deliveryOneShotStart(numero_livraison, product1to16, presetNetL, compartment);
        recordJobId(r, node, from, mc.transportKey);
        return r;
    }

    // ✅ (4 août 2026, demande Paul) — expose api_scanProductNames() (jusqu'ici
    // accessible UNIQUEMENT depuis RegisterTabFragment) au niveau API, pour que
    // /v1/register/scan-products (ApiServer) puisse aussi peupler
    // RegisterProductStore — même mécanisme et même cache que le scan auto UI
    // (onTabActivated) ou le bouton manuel "🔍 Scan produits". N'écrit PAS
    // directement dans le Spinner (pas d'UI ici) — seulement dans le cache
    // SQLite partagé, que l'UI réapplique ensuite via applierDescriptionsProduits().
    public ApiResult api_scanProductNames(Integer lcrnode_dec, Integer from_dec, String media, String bt_mac) {
        int node = normNode(lcrnode_dec); int from = normFrom(from_dec);
        MediaCtx mc = resolveMediaCtx(media, bt_mac, node, from);
        // Même garde que le OneShot — pas de scan pendant une livraison active.
        ApiResult gate = option3_startGate(mc, node, "ScanProducts");
        if (gate != null) return gate;
        if (mc.dc == null) return ApiResult.fail("ScanProducts: 0 - Controller introuvable", "NO_CONTROLLER");

        String serialId = null;
        try {
            com.pa.lcr.lcp.ApiResult vr = mc.dc.api_registerValidate(null, node, null, null, null);
            if (vr != null && vr.data != null) serialId = vr.data.optString("serial_id", null);
        } catch (Exception ignored) {}

        try {
            java.util.List<LcpLink.ProductScanResult> results = mc.dc.api_scanProductNames(null);

            if (serialId != null && !serialId.trim().isEmpty()) {
                try {
                    com.pa.lcr.lcp.storage.RegisterProductStore store =
                            new com.pa.lcr.lcp.storage.RegisterProductStore(appCtx);
                    store.upsertAll(serialId.trim(), node, results);
                    store.close();
                } catch (Exception e) {
                    android.util.Log.w("ApiFacade", "api_scanProductNames: écriture cache ERR: " + e.getMessage());
                    try { com.pa.lcr.lcp.log.LogBus.err(node, "MultiRegisterApiFacadeImpl.api_scanProductNames", e); } catch (Exception ignored) {}
                }
            }

            org.json.JSONObject data = new org.json.JSONObject();
            org.json.JSONArray arr = new org.json.JSONArray();
            for (LcpLink.ProductScanResult r : results) {
                org.json.JSONObject o = new org.json.JSONObject();
                try {
                    o.put("noteIdx", r.noteIdx);
                    o.put("description", r.description);
                    o.put("isPropane", r.isPropane);
                    o.put("label", r.toSpinnerLabel());
                } catch (Exception ignored) {}
                arr.put(o);
            }
            try { data.put("products", arr); } catch (Exception ignored) {}
            return ApiResult.ok("Scan produits OK — " + results.size() + " produits", data);
        } catch (java.io.IOException e) {
            return ApiResult.fail("ScanProducts: 0 - " + e.getMessage(), "ERR_LCP_SCAN_PRODUCTS");
        } catch (Exception e) {
            return ApiResult.fail("ScanProducts: 0 - " + e.getMessage(), "ERR_SCAN_PRODUCTS");
        }
    }

    @Override
    public ApiResult api_deliveryContinue(String jobId, Integer lcrnode_dec) {
        DeliveryController dc = resolveJobController(jobId, lcrnode_dec);
        if (dc == null) return ApiResult.fail("Continue: 0 - Controller introuvable (node/job).", "NO_CONTROLLER");
        return dc.api_deliveryContinue(jobId);
    }

    @Override
    public ApiResult api_deliveryTerminate(String jobId, Integer lcrnode_dec) {
        DeliveryController dc = resolveJobController(jobId, lcrnode_dec);
        if (dc == null) return ApiResult.fail("Terminate: 0 - Controller introuvable (node/job).", "NO_CONTROLLER");
        return dc.api_deliveryTerminate(jobId);
    }

    @Override
    public ApiResult api_deliveryJobGet(String jobId, Integer lcrnode_dec) {
        DeliveryController dc = resolveJobController(jobId, lcrnode_dec);
        if (dc == null) return ApiResult.fail("Job: 0 - Controller introuvable (node/job).", "NO_CONTROLLER");
        return dc.api_deliveryJobGet(jobId);
    }

    @Override
    public ApiResult api_registerValidate(String numero_livraison, Integer expected_lcrnode_dec, Integer from_dec,
                                         String expected_serial_id, Integer expected_product_number, String expected_compartment) {
        int node = normNode(expected_lcrnode_dec); int from = normFrom(from_dec);
        DeliveryController dc = requireSession(node, from);
        if (dc == null) return ApiResult.fail("Validate: 0 - USB non prêt.", "ERR_USB_PORT_NOT_READY");
        return dc.api_registerValidate(numero_livraison, expected_lcrnode_dec, expected_serial_id, expected_product_number, expected_compartment);
    }

    @Override
    public ApiResult api_registerValidate(String numero_livraison, Integer expected_lcrnode_dec, Integer from_dec,
                                         String expected_serial_id, Integer expected_product_number, String expected_compartment,
                                         String media, String bt_mac) {
        int node = normNode(expected_lcrnode_dec); int from = normFrom(from_dec);
        String m = (media == null) ? "" : media.trim().toLowerCase(Locale.ROOT);
        if (m.isEmpty() || "auto".equals(m)) {
            String activeKey = MediaTransportManager.getActiveKeyStatic();
            m = (activeKey != null && activeKey.startsWith("BT:")) ? "bt" : "usb";
        }
        if ("usb".equals(m)) {
            DeliveryController dc = requireSession(node, from);
            if (dc == null) return ApiResult.fail("Validate: 0 - USB non prêt.", "ERR_USB_PORT_NOT_READY");
            ApiResult r = dc.api_registerValidate(numero_livraison, expected_lcrnode_dec, expected_serial_id, expected_product_number, expected_compartment);
            try { emitRegisterState(node, from, sessions.getExpectedSerial(node), MediaTransportManager.KEY_USB, (r != null ? r.data : null), false); } catch (Exception ignored) {}
            return r;
        }
        if ("bt".equals(m) || "bluetooth".equals(m)) {
            String key = resolveBtKeyOrActive(bt_mac);
            if (key == null) return ApiResult.fail("Validate: 0 - Aucun BT actif (appelle bt/activate)", "ERR_NO_ACTIVE_BT");
            TransportIo io = (mediaMgr != null) ? mediaMgr.getByKey(key) : null;
            if (io == null || !io.isOpen()) return ApiResult.fail("Validate: 0 - BT non connecté", "ERR_BT_NOT_CONNECTED");
            DeliveryController dc = sessions.getOrCreate(key, node, from, io);
            if (dc == null) return ApiResult.fail("Validate: 0 - Controller introuvable", "NO_CONTROLLER");
            ApiResult r = dc.api_registerValidate(numero_livraison, expected_lcrnode_dec, expected_serial_id, expected_product_number, expected_compartment);
            try { emitRegisterState(node, from, sessions.getExpectedSerial(node), key, (r != null ? r.data : null), false); } catch (Exception ignored) {}
            return r;
        }
        return ApiResult.fail("Validate: 0 - media invalide", "ERR_MEDIA_INVALID");
    }

    @Override
    public ApiResult api_ticketReprintCurrent(Integer lcrnode_dec, Integer from_dec) {
        return api_ticketReprintCurrent(lcrnode_dec, from_dec, null, null);
    }

    @Override
    public ApiResult api_ticketReprintCurrent(Integer lcrnode_dec, Integer from_dec, String media, String bt_mac) {
        int node = normNode(lcrnode_dec); int from = normFrom(from_dec);
        String m = (media == null) ? "" : media.trim().toLowerCase(Locale.ROOT);
        if (m.isEmpty() || "auto".equals(m)) {
            String activeKey = MediaTransportManager.getActiveKeyStatic();
            m = (activeKey != null && activeKey.startsWith("BT:")) ? "bt" : "usb";
        }
        if ("usb".equals(m)) {
            DeliveryController dc = requireSession(node, from);
            if (dc == null) return ApiResult.fail("Reprint: 0 - USB non prêt.", "ERR_USB_PORT_NOT_READY");
            return dc.api_ticketReprintCurrent();
        }
        if ("bt".equals(m) || "bluetooth".equals(m)) {
            String key = resolveBtKeyOrActive(bt_mac);
            if (key == null) return ApiResult.fail("Reprint: 0 - Aucun BT actif (appelle bt/activate)", "ERR_NO_ACTIVE_BT");
            TransportIo io = (mediaMgr != null) ? mediaMgr.getByKey(key) : null;
            if (io == null || !io.isOpen()) return ApiResult.fail("Reprint: 0 - BT non connecté", "ERR_BT_NOT_CONNECTED");
            DeliveryController dc = sessions.getOrCreate(key, node, from, io);
            if (dc == null) return ApiResult.fail("Reprint: 0 - Controller introuvable", "NO_CONTROLLER");
            return dc.api_ticketReprintCurrent();
        }
        return ApiResult.fail("Reprint: 0 - media invalide", "ERR_MEDIA_INVALID");
    }

    @Override
    public ApiResult api_dbDump() {
        try {
            String name = "lcr_delivery_" + DeliveryApiFacadeImpl.utcStampPublic() + ".json";
            boolean ok = sessions.getStore().dumpJsonToDownloads(appCtx, name);
            if (!ok) return ApiResult.fail("DB Dump: 0 - Failed", "DB_DUMP_FAIL");
            JSONObject d = new JSONObject();
            d.put("fileName", name);
            return ApiResult.ok("DB Dump: 1 - OK", d);
        } catch (Exception e) {
            JSONObject d = new JSONObject();
            try { d.put("detail", (e.getMessage() != null) ? e.getMessage() : ""); } catch (Exception ignored) {}
            return ApiResult.fail("DB Dump: 0 - Failed", "DB_DUMP_FAIL", d);
        }
    }

    // ✅ (4 août 2026, demande Paul) — retourne le JSON brut du dump (même
    // contenu que api_dbDump(), sans écrire dans Downloads) pour téléchargement
    // direct côté support via /v1/db/dump/download.
    public String api_dbDumpJson() {
        return sessions.getStore().buildDumpJson();
    }

    @Override
    public ApiResult api_tickWait(Integer lcrnode_dec, Long since_seq, Integer wait_ms) {
        int node = normNode(lcrnode_dec);
        long since = (since_seq != null) ? since_seq : 0L;
        long wait = (wait_ms != null) ? wait_ms.longValue() : 25_000L;
        DeliveryController dc = requireSession(node, lastFromHint);
        if (dc == null) return ApiResult.fail("Tick: 0 - USB non prêt.", "ERR_USB_PORT_NOT_READY");
        return dc.api_tickWait(since, wait);
    }

    @Override
    public ApiResult api_deliveryStatusB(Integer lcrnode_dec, Integer from_dec, String media, String bt_mac) {
        int node = normNode(lcrnode_dec);
        int from = normFrom(from_dec);
        String m = (media == null) ? "usb" : media.trim().toLowerCase(Locale.ROOT);
        if (m.isEmpty()) m = "usb";
        if ("bt".equals(m) || "bluetooth".equals(m)) {
            String key = resolveBtKeyOrActive(bt_mac);
            if (key == null) return ApiResult.fail("StatusB: 0 - Aucun BT actif", "ERR_NO_ACTIVE_BT");
            TransportIo io = (mediaMgr != null) ? mediaMgr.getByKey(key) : null;
            if (io == null || !io.isOpen()) return ApiResult.fail("StatusB: 0 - BT non connecté", "ERR_BT_NOT_CONNECTED");
            DeliveryController dc = sessions.getOrCreate(key, node, from, io);
            if (dc == null) return ApiResult.fail("StatusB: 0 - Controller introuvable", "NO_CONTROLLER");
            return dc.api_deliveryStatusB();
        }
        DeliveryController dc = requireSession(node, from);
        if (dc == null) return ApiResult.fail("StatusB: 0 - USB non prêt", "ERR_USB_PORT_NOT_READY");
        return dc.api_deliveryStatusB();
    }
    
    @Override
    public boolean api_isDeliveryActive() { return isAnyDeliveryActive(); }

    @Override
    public ApiResult api_printerStatus(Integer lcrnode_dec, Integer from_dec, String media, String bt_mac) {
        int node = normNode(lcrnode_dec);
        int from = normFrom(from_dec);
        String m = (media == null) ? "usb" : media.trim().toLowerCase(Locale.ROOT);
        if (m.isEmpty()) m = "usb";
        if ("bt".equals(m) || "bluetooth".equals(m)) {
            String key = resolveBtKeyOrActive(bt_mac);
            if (key == null) return ApiResult.fail("Printer: 0 - Aucun BT actif", "ERR_NO_ACTIVE_BT");
            TransportIo io = (mediaMgr != null) ? mediaMgr.getByKey(key) : null;
            if (io == null || !io.isOpen()) return ApiResult.fail("Printer: 0 - BT non connecté", "ERR_BT_NOT_CONNECTED");
            DeliveryController dc = sessions.getOrCreate(key, node, from, io);
            if (dc == null) return ApiResult.fail("Printer: 0 - Controller introuvable", "NO_CONTROLLER");
            return dc.api_printerStatus();
        }
        DeliveryController dc = requireSession(node, from);
        if (dc == null) return ApiResult.fail("Printer: 0 - USB non prêt", "ERR_USB_PORT_NOT_READY");
        return dc.api_printerStatus();
    }    
    
    @Override
    public ApiResult api_deliveryAlignA(Integer lcrnode_dec, Integer from_dec, String media, String bt_mac) {
        int node = normNode(lcrnode_dec); int from = normFrom(from_dec);
        String m = (media == null) ? "usb" : media.trim().toLowerCase(Locale.ROOT);
        if (m.isEmpty()) m = "usb";
        if ("usb".equals(m)) {
            DeliveryController dc = requireSession(node, from);
            if (dc == null) return ApiResult.fail("Align A: 0 - USB non prêt.", "ERR_USB_PORT_NOT_READY");
            return dc.api_deliveryAlignA();
        }
        if ("bt".equals(m) || "bluetooth".equals(m)) {
            String key = resolveBtKeyOrActive(bt_mac);
            if (key == null) return ApiResult.fail("Align A: 0 - Aucun BT actif (appelle bt/activate)", "ERR_NO_ACTIVE_BT");
            TransportIo io = (mediaMgr != null) ? mediaMgr.getByKey(key) : null;
            if (io == null || !io.isOpen()) return ApiResult.fail("Align A: 0 - BT non connecté", "ERR_BT_NOT_CONNECTED");
            DeliveryController dc = sessions.getOrCreate(key, node, from, io);
            if (dc == null) return ApiResult.fail("Align A: 0 - BT non prêt.", "ERR_BT_NOT_CONNECTED");
            try { emitRegisterState(node, from, sessions.getExpectedSerial(node), key, null, false); } catch (Exception ignored) {}
            return dc.api_deliveryAlignA();
        }
        return ApiResult.fail("Align A: 0 - media invalide", "ERR_MEDIA_INVALID");
    }

    // =========================================================
    // ✅ Truck Profile
    // =========================================================

    @Override
    public ApiResult api_profileSave(String truck_id, String bt_mac, String bt_name,
                                      Integer lcrnode_dec, String serial_id,
                                      Integer default_product, String compartments_json,
                                      String notes) {
        try {
            if (truck_id == null || truck_id.trim().isEmpty())
                return ApiResult.fail("Profile: 0 - truck_id requis", "ERR_TRUCK_ID_REQUIRED");
            org.json.JSONArray comp = null;
            if (compartments_json != null && !compartments_json.trim().isEmpty()) {
                try { comp = new org.json.JSONArray(compartments_json); } catch (Exception ignored) {}
            }
            JSONObject result = truckProfileStore.saveProfile(
                    truck_id.trim(), bt_mac, bt_name, lcrnode_dec,
                    serial_id, default_product, comp, notes);
            if (result == null) return ApiResult.fail("Profile: 0 - Erreur sauvegarde", "ERR_PROFILE_SAVE");
            return ApiResult.ok("Profile: 1 - Sauvegardé", result);
        } catch (Exception e) {
            return ApiResult.fail("Profile: 0 - " + e.getMessage(), "ERR_PROFILE_SAVE");
        }
    }

    @Override
    public ApiResult api_profileList() {
        try {
            org.json.JSONArray list = truckProfileStore.listProfiles();
            JSONObject d = new JSONObject();
            d.put("profiles", list);
            d.put("count", list.length());
            return ApiResult.ok("Profile: 1 - " + list.length() + " profil(s)", d);
        } catch (Exception e) {
            return ApiResult.fail("Profile: 0 - " + e.getMessage(), "ERR_PROFILE_LIST");
        }
    }

    @Override
    public ApiResult api_profileActive() {
        try {
            JSONObject profile = truckProfileStore.getActiveProfile();
            if (profile == null) return ApiResult.fail("Profile: 0 - Aucun profil actif", "ERR_NO_ACTIVE_PROFILE");
            return ApiResult.ok("Profile: 1 - Profil actif", profile);
        } catch (Exception e) {
            return ApiResult.fail("Profile: 0 - " + e.getMessage(), "ERR_PROFILE_ACTIVE");
        }
    }

    @Override
    public ApiResult api_profileActivate(String truck_id) {
        try {
            if (truck_id == null || truck_id.trim().isEmpty())
                return ApiResult.fail("Profile: 0 - truck_id requis", "ERR_TRUCK_ID_REQUIRED");
            JSONObject profile = truckProfileStore.activateProfile(truck_id.trim());
            if (profile == null)
                return ApiResult.fail("Profile: 0 - Profil introuvable: " + truck_id, "ERR_PROFILE_NOT_FOUND");
            // Auto-connect BT si mac disponible
            String btMac = profile.optString("bt_mac", null);
            String btName = profile.optString("bt_name", null);
            JSONObject connectResult = null;
            if (btMac != null && !btMac.trim().isEmpty()) {
                try {
                    ApiResult btResult = api_btActivate();
                    if (btResult != null) connectResult = btResult.toJson();
                } catch (Exception ignored) {}
            }
            JSONObject d = new JSONObject();
            d.put("truck_id",      truck_id);
            d.put("profile",       profile);
            d.put("bt_connected",  connectResult != null ? 1 : 0);
            d.put("bt_result",     connectResult);
            return ApiResult.ok("Profile: 1 - Activé: " + truck_id, d);
        } catch (Exception e) {
            return ApiResult.fail("Profile: 0 - " + e.getMessage(), "ERR_PROFILE_ACTIVATE");
        }
    }

    @Override
    public ApiResult api_profileValidate(String truck_id, String actual_bt_mac,
                                          String actual_bt_name, Integer actual_lcrnode,
                                          String actual_serial_id, String delivery_uid) {
        try {
            if (truck_id == null || truck_id.trim().isEmpty())
                return ApiResult.fail("Profile: 0 - truck_id requis", "ERR_TRUCK_ID_REQUIRED");
            JSONObject result = truckProfileStore.validateAndDetectDrift(
                    truck_id.trim(), actual_bt_mac, actual_bt_name,
                    actual_lcrnode, actual_serial_id, delivery_uid);
            if (result == null)
                return ApiResult.fail("Profile: 0 - Erreur validation", "ERR_PROFILE_VALIDATE");
            boolean hasDrift = result.optInt("drift_count", 0) > 0;
            String msg = hasDrift
                    ? "Profile: 1 - " + result.optInt("drift_count") + " divergence(s) détectée(s)"
                    : "Profile: 1 - OK aucune divergence";
            return ApiResult.ok(msg, result);
        } catch (Exception e) {
            return ApiResult.fail("Profile: 0 - " + e.getMessage(), "ERR_PROFILE_VALIDATE");
        }
    }

    @Override
    public ApiResult api_profileDrift(String truck_id, boolean only_unacked) {
        try {
            org.json.JSONArray drifts = truckProfileStore.getDrifts(truck_id, only_unacked);
            JSONObject d = new JSONObject();
            d.put("truck_id",    truck_id);
            d.put("drifts",      drifts);
            d.put("count",       drifts.length());
            d.put("only_unacked", only_unacked ? 1 : 0);
            return ApiResult.ok("Profile Drift: 1 - " + drifts.length() + " divergence(s)", d);
        } catch (Exception e) {
            return ApiResult.fail("Profile Drift: 0 - " + e.getMessage(), "ERR_PROFILE_DRIFT");
        }
    }

    @Override
    public ApiResult api_profileAcknowledge(String truck_id) {
        try {
            boolean ok = truckProfileStore.acknowledgeDrift(truck_id);
            JSONObject d = new JSONObject();
            d.put("truck_id",     truck_id);
            d.put("acknowledged", ok ? 1 : 0);
            return ok
                    ? ApiResult.ok("Profile: 1 - Divergences acquittées", d)
                    : ApiResult.fail("Profile: 0 - Erreur acquittement", "ERR_PROFILE_ACK", d);
        } catch (Exception e) {
            return ApiResult.fail("Profile: 0 - " + e.getMessage(), "ERR_PROFILE_ACK");
        }
    }

    @Override
    public ApiResult api_profileDelete(String truck_id) {
        try {
            if (truck_id == null || truck_id.trim().isEmpty())
                return ApiResult.fail("Profile: 0 - truck_id requis", "ERR_TRUCK_ID_REQUIRED");
            boolean ok = truckProfileStore.deleteProfile(truck_id.trim());
            JSONObject d = new JSONObject();
            d.put("truck_id", truck_id);
            d.put("deleted",  ok ? 1 : 0);
            return ok
                    ? ApiResult.ok("Profile: 1 - Supprimé: " + truck_id, d)
                    : ApiResult.fail("Profile: 0 - Profil introuvable: " + truck_id, "ERR_PROFILE_NOT_FOUND", d);
        } catch (Exception e) {
            return ApiResult.fail("Profile: 0 - " + e.getMessage(), "ERR_PROFILE_DELETE");
        }
    }
    /**
     * Texte ligne par ligne vers l'imprimante du registre (MSG_PRINT_TEXT), meme
     * resolution de session que api_ticketReprintCurrent (media auto = BT si le
     * transport actif est BT, sinon USB). Une ligne a la fois, 150 ms entre les
     * lignes (comme "Impression custom" de RegisterTabFragment).
     */
    @Override
    public ApiResult api_printTextLines(Integer lcrnode_dec, Integer from_dec, String media, String bt_mac,
                                        java.util.List<String> lines) {
        return api_printTextLines(lcrnode_dec, from_dec, media, bt_mac, lines, 150);
    }

    /** Pause (ms) entre deux lignes choisie par l'appelant (champ "delay_ms" de /v1/print/text) ; 150 par defaut. */
    @Override
    public ApiResult api_printTextLines(Integer lcrnode_dec, Integer from_dec, String media, String bt_mac,
                                        java.util.List<String> lines, int pauseMs) {
        if (lines == null || lines.isEmpty()) {
            return ApiResult.fail("PrintText: 0 - aucune ligne", "ERR_NO_LINES");
        }
        int node = normNode(lcrnode_dec); int from = normFrom(from_dec);
        String m = (media == null) ? "" : media.trim().toLowerCase(Locale.ROOT);
        if (m.isEmpty() || "auto".equals(m)) {
            String activeKey = MediaTransportManager.getActiveKeyStatic();
            m = (activeKey != null && activeKey.startsWith("BT:")) ? "bt" : "usb";
        }
        DeliveryController dc;
        if ("usb".equals(m)) {
            dc = requireSession(node, from);
            if (dc == null) return ApiResult.fail("PrintText: 0 - USB non prêt.", "ERR_USB_PORT_NOT_READY");
        } else if ("bt".equals(m) || "bluetooth".equals(m)) {
            String key = resolveBtKeyOrActive(bt_mac);
            if (key == null) return ApiResult.fail("PrintText: 0 - Aucun BT actif", "ERR_NO_ACTIVE_BT");
            TransportIo io = (mediaMgr != null) ? mediaMgr.getByKey(key) : null;
            if (io == null || !io.isOpen()) return ApiResult.fail("PrintText: 0 - BT non connecté", "ERR_BT_NOT_CONNECTED");
            dc = sessions.getOrCreate(key, node, from, io);
            if (dc == null) return ApiResult.fail("PrintText: 0 - Controller introuvable", "NO_CONTROLLER");
        } else {
            return ApiResult.fail("PrintText: 0 - media invalide", "ERR_MEDIA_INVALID");
        }
        dc.printInProgress = true;
        try {
            int total = lines.size();
            for (int i = 0; i < total; i++) {
                ApiResult r = dc.api_printTextLine(lines.get(i));
                if (r == null || r.code != 1) {
                    String why = (r == null) ? "null" : r.msg;
                    return ApiResult.fail("PrintText: ligne " + (i + 1) + "/" + total + " en erreur — " + why, "PRINT_ERR");
                }
                if (pauseMs > 0) {
                    try { Thread.sleep(pauseMs); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
            }
            org.json.JSONObject d = new org.json.JSONObject();
            try { d.put("lines", total); } catch (Exception ignored) {}
            return ApiResult.ok("PrintText: " + total + " ligne(s) envoyée(s)", d);
        } finally {
            dc.printInProgress = false;
        }
    }
}
