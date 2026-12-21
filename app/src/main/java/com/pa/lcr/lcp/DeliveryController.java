package com.pa.lcr.lcp;

// ═══════════════════════════════════════════════════════════════════════
// COMPATIBILITÉ ANDROID : API 28 (Android 9) → API 35 (Android 15)
// ───────────────────────────────────────────────────────────────────────
// Toute modification de ce fichier doit être testée sur :
//   · Android 9  (API 28) — Samsung SM-T397U  · ADB 192.168.134.105:5555
//   · Android 15 (API 35) — Samsung R52X508K2DR · ADB 192.168.134.126:5555
//
// Règles obligatoires :
//   1. Détecter la version à l'exécution via Build.VERSION.SDK_INT
//   2. Appliquer le comportement EXPLICITEMENT par version — pas de spéculation
//   3. Ne jamais utiliser d'API introduite après API 28 sans guard de version
//   4. registerReceiver() : RECEIVER_NOT_EXPORTED ou RECEIVER_EXPORTED sur API 34+
//   5. PendingIntent     : FLAG_IMMUTABLE sur API 31+ · FLAG_MUTABLE + guard sur API 34+
//   6. startForeground() : type obligatoire sur API 34+ — doit matcher le manifest
//
// Constantes utiles :
//   Build.VERSION_CODES.P                = 28  (Android 9)
//   Build.VERSION_CODES.Q                = 29  (Android 10)
//   Build.VERSION_CODES.S                = 31  (Android 12)
//   Build.VERSION_CODES.TIRAMISU         = 33  (Android 13)
//   Build.VERSION_CODES.UPSIDE_DOWN_CAKE = 34  (Android 14)
//   Build.VERSION_CODES.VANILLA_ICE_CREAM= 35  (Android 15)
// ═══════════════════════════════════════════════════════════════════════

import com.pa.lcr.lcp.storage.DeliveryLogStore;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import java.util.concurrent.ConcurrentHashMap;
import java.util.ArrayDeque;
/**
 * DeliveryController
 *
 * Correctifs ARMED (API OneShot):
 * - ARMED n'est PAS "RUNNING_PAUSED" (car deliveryActive=0). On reste CONNECTED et on expose armed=1.
 * - api_deliveryContinue() doit envoyer RUN même si l'état UI n'est pas RUNNING_PAUSED (cas ARMED).
 * - api_deliveryJobGet(): si deliveryActive=0 et jamais actif -> PENDING + armed=1 + state CONNECTED + live_status ARMED.
 *
 * Correctifs champs binaires:
 * - ticket_no DOIT etre le TicketNumber du registre (#23) et donc lu en U32 (4 bytes).
 * - sale_no DOIT etre le SaleNumber du registre (#22) et donc lu en U32 (4 bytes).
 * - ✅ AJOUTÉ (28 août 2026) — règle officielle fabricant : #22 (SaleNumber)
 *   s'incrémente AU DÉBUT de la livraison (fiable dès le départ) ; #23
 *   (TicketNumber) ne s'incrémente qu'APRÈS impression du ticket (fiable
 *   seulement à la fin, reste à 0 si jamais imprimé). Voir détail complet
 *   au-dessus de readTicketNo23Uncached()/readSaleNo22().
 *
 * FIX (concordance compteur/UI vs API/Field Service):
 * - Quantité envoyée = compteurs affichés (#44/#45) scaled avec #39.
 * - AUCUNE baseline dépendante du timing de polling.
 *
 * AJOUT (API "UI-like"):
 * - Pause WAIT_FLOW_ON qui se désactive dès que la progression démarre.
 * - Pause FLOW_OFF_CONFIRMING/FLOW_OFF_CONFIRMED basée sur stagnation >= 10s (NO_FLOW_CONFIRM_MS).
 * - Si FLOW_OFF_CONFIRMED et preset non atteint => demande CONTINUER ou TERMINER.
 * - Throttling JobGet pour éviter le polling trop rapide (cache + next_poll_ms).
 *
 * ✅ Correctifs ajoutés:
 * - Évite "Continue 2 fois" : après Continue, on met à jour lastOkData pour servir RUNNING sous RATE_LIMIT.
 * - LCP lock global UI+API : sérialise les transactions LCP et réduit les rc=0x26 liés aux chevauchements.
 * - Cache "ENDING" immédiat lors de Terminate pour stabilité sous RATE_LIMIT.
 * - Filet "startingAfterContinue" dans JobGet (RUN demandé mais deliveryActive pas encore monté).
 *
 * ✅ SQLite transactions (optionnel, baseline-safe):
 * - Inscriptions dans delivery_summary / delivery_attempt / delivery_event via DeliveryLogStore.
 * - Si store non injecté: no-op (aucun impact).
 *
 * ✅ B+ TickBus (change-driven):
 * - Incrémente un seq dès que NET/GROSS OU dev/prn OU delStatus/delCode OU state change.
 * - Expose api_tickWait(sinceSeq, waitMs) (long-poll cache-only) pour Field Service Mobile.
 */
public final class DeliveryController implements DeliveryControllerPort {

    // =========================================================
    // OPTIONAL SQLite store (injected)
    // =========================================================
    private volatile DeliveryLogStore logStore;

    /** Injection optionnelle. Si non appelé => aucune écriture DB (baseline-safe). */
    public void setLogStore(DeliveryLogStore store) {
        this.logStore = store;
    }

    // -------------------------
    // JSON safe put / safe copy
    // -------------------------
    private static void safeJsonPut(JSONObject o, String k, Object v) {
        if (o == null) return;
        try { o.put(k, v); } catch (Exception ignore) {}
    }

    // ✅ FIX build: org.json.JSONObject(String) throws checked JSONException -> must be caught.
    private static JSONObject safeJsonCopy(JSONObject src) {
        if (src == null) return null;
        try {
            return new JSONObject(src.toString());
        } catch (JSONException e) {
            JSONObject o = new JSONObject();
            try {
                o.put("copy_error", (e.getMessage() != null) ? e.getMessage() : "JSONException");
            } catch (JSONException ignored) {}
            return o;
        }
    }

// =========================================================
// ✅ A2: Tagging erreurs par niveau dans les payloads API
// - level: MEDIA | TRANSPORT | LCP | REGISTER | DELIVERY | UNKNOWN
// - where : contexte court
// - detail: message technique
// =========================================================
private static void tagErrorLevel(JSONObject d, String level, String where, Exception e) {
    // ✅ A3.1: TRANSPORT déterministe si TransportException
    boolean isTransport = false;
    try {
        isTransport = (e instanceof LcpLink.TransportException);
    } catch (Exception ignored) {}

    String lvl = level;
    if (isTransport) {
        lvl = "TRANSPORT";
    } else if (lvl == null || lvl.trim().isEmpty()) {
        lvl = "UNKNOWN";
    }

    try { safeJsonPut(d, "level", lvl); } catch (Exception ignored) {}
    try { safeJsonPut(d, "where", where); } catch (Exception ignored) {}

    if (e != null) {
        String m0 = (e.getMessage() != null) ? e.getMessage() : e.getClass().getSimpleName();
        try { safeJsonPut(d, "detail", m0); } catch (Exception ignored) {}

        // classification simple (help debug)
        try {
            if (isTransport) {
                safeJsonPut(d, "class", "TRANSPORT");
            } else if (m0.contains("rc=0x26") || m0.contains("rc=0X26")
                    || m0.contains("Queued timeout") || m0.contains("Timeout waiting LCP")) {
                safeJsonPut(d, "class", "LCP");
            } else {
                safeJsonPut(d, "class", "UNKNOWN");
            }
        } catch (Exception ignored) {}
    }
}

// =========================================================
// ✅ REPRO (always-on, DB) - logs de changements (sans TX/RX)
// 1 attempt long-vivant: __REPRO__ / REPRO-<utc>
// =========================================================
private volatile long reproAttemptId = 0L;
private volatile String reproTicketKey = null;
private final ArrayDeque<PendingReproEvent> reproPending = new ArrayDeque<>();
private static final int REPRO_PENDING_MAX = 200;

private static final class PendingReproEvent {
    final String level, type, message, dataJson;
    PendingReproEvent(String level, String type, String message, String dataJson) {
        this.level = level;
        this.type = type;
        this.message = message;
        this.dataJson = dataJson;
    }
}

private void reproStartIfNeeded() {
    DeliveryLogStore store = this.logStore;
    if (store == null) return;
    if (reproAttemptId > 0) return;

    if (reproTicketKey == null || reproTicketKey.trim().isEmpty()) {
        reproTicketKey = "REPRO-" + msToUtcIso(System.currentTimeMillis());
    }

    // Summary repère (best-effort)
    store.upsertSummaryAsync("__REPRO__", reproTicketKey, null,
            "REPRO_OPEN", DeliveryLogStore.SOURCE_UI, null, null, null);

    store.openAttemptAsync("__REPRO__", reproTicketKey, DeliveryLogStore.SOURCE_UI, null, attemptId -> {
        reproAttemptId = attemptId;
        // Flush pending
        try {
            while (!reproPending.isEmpty()) {
                PendingReproEvent e = reproPending.removeFirst();
                store.addEventAsync(attemptId, e.level, e.type, e.message, e.dataJson);
            }
        } catch (Exception ignored) {}
    });
}

private void reproStopBestEffort(String reason) {
    DeliveryLogStore store = this.logStore;
    long id = reproAttemptId;
    reproAttemptId = 0L;
    if (store == null || id <= 0) return;

    JSONObject d = new JSONObject();
    safeJsonPut(d, "reason", (reason != null) ? reason : "");
    safeJsonPut(d, "media", resolveActiveMedia());
    safeJsonPut(d, "transport_key", (link != null) ? link.getTransportKey() : JSONObject.NULL);
    safeJsonPut(d, "to", (link != null) ? (link.getToAddr() & 0xFF) : -1);
    safeJsonPut(d, "from", (link != null) ? (link.getHostAddr() & 0xFF) : -1);

    store.addEventAsync(id, DeliveryLogStore.LEVEL_INFO, "APP_STOP", "Repro session stop", d.toString());
    store.closeAttemptAsync(id, "DONE", d.toString(), null);

    store.upsertSummaryAsync("__REPRO__", reproTicketKey, null,
            "REPRO_CLOSED", DeliveryLogStore.SOURCE_UI, null, null, null);
    try { reproPending.clear(); } catch (Exception ignored) {}
}

private void reproEvent(String level, String type, String message, JSONObject data) {
    DeliveryLogStore store = this.logStore;
    if (store == null) return;

    reproStartIfNeeded();

    String json = (data != null) ? data.toString() : null;
    long id = reproAttemptId;

    if (id > 0) {
        store.addEventAsync(id, level, type, message, json);
        return;
    }

    // Attempt pas encore prêt -> buffer
    try {
        if (reproPending.size() >= REPRO_PENDING_MAX) reproPending.removeFirst();
        reproPending.addLast(new PendingReproEvent(level, type, message, json));
    } catch (Exception ignored) {}
}


    // =========================================================
    // ✅ FIX CRITIQUE (6 août 2026, demande Paul — "j'ai eu le même résultat
    // par BT et par USB" — confirmé : ça élimine la piste "qualité radio BT",
    // pointe vers un problème commun aux deux transports) — trouvé : ce
    // verrou était déclaré "global" dans le commentaire mais était en
    // réalité un simple champ D'INSTANCE (private final Object, sans
    // static) — donc propre à CHAQUE DeliveryController, pas partagé entre
    // eux. Si deux instances existent en même temps pour le MÊME registre
    // physique (exactement la classe de bug chassée toute la journée —
    // sessions dupliquées, références périmées), chacune avait son propre
    // verrou et rien n'empêchait deux transactions LCP simultanées sur le
    // même registre — la "source majeure de rc=0x26" selon le commentaire
    // original lui-même. Ce n'est pas lié au transport (BT/USB), d'où le
    // même symptôme sur les deux. Corrigé : verrou statique, partagé entre
    // TOUTES les instances de DeliveryController, indexé par node (le
    // registre physique réel) — deux instances pour le même node se
    // sérialisent maintenant vraiment entre elles.
    // ✅ FIX (6 août 2026) — utilise maintenant LcpNodeLocks (verrou partagé,
    // accessible aussi depuis RegisterSessionManager.probeSerial()) au lieu
    // d'une map locale à cette classe — voir LcpNodeLocks pour le détail
    // complet du problème que ça règle.
    // ✅ FIX CRITIQUE (7 août 2026) — synchronized remplacé par
    // tryLock(timeout) — voir LcpNodeLocks pour le détail complet. Sans ça,
    // une session morte avec un thread bloqué dans une lecture bas niveau
    // pouvait geler indéfiniment TOUTE nouvelle session sur le même node.
    private interface LcpOp<T> { T run() throws Exception; }

    private int resolveLcpNode() {
        int node = -1;
        try { if (link != null) node = link.getToAddr(); } catch (Exception ignored) {}
        return node;
    }

    private <T> T withLcpLock(LcpOp<T> op) throws Exception {
        int node = resolveLcpNode();
        java.util.concurrent.locks.ReentrantLock lock;
        try {
            lock = LcpNodeLocks.tryAcquire(node, LcpNodeLocks.LOCK_TIMEOUT_MS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new java.io.IOException("Interrompu en attendant le verrou LCP (node=" + node + ")");
        }
        if (lock == null) {
            throw new java.io.IOException("Timeout verrou LCP (node=" + node + ") — probablement une "
                + "session morte bloquée dans une lecture bas niveau, jamais relâché après "
                + LcpNodeLocks.LOCK_TIMEOUT_MS + "ms");
        }
        try {
            return op.run();
        } finally {
            LcpNodeLocks.release(lock);
        }
    }

    private void withLcpLockVoid(LcpOp<Void> op) throws Exception {
        withLcpLock(op);
    }

    // Wrappers LCP
    private int[] lcpDeliveryStatus() throws Exception { return withLcpLock(() -> link.opDeliveryStatus()); }

    // ✅ AJOUTÉ (28 août 2026, demande Paul — "s'il y avait une livraison
    // en cours il ferait quoi, le tab nous ramènerait automatiquement à
    // running_flowing") — vraie lecture SYNCHRONE, directe, du registre —
    // pas basée sur l'historique BD (qui ne voit qu'une livraison déjà
    // TERMINÉE, jamais une en cours). Utilisée par le chemin de
    // reconnexion automatique (RegisterConnectionHelper) pour décider,
    // AVANT d'appeler lancerLivraison(), si le registre coule vraiment
    // en ce moment — auquel cas il ne faut RIEN réarmer, juste laisser
    // le state machine déjà en place (requestStatus/requestLiveSample,
    // appelés juste avant) refléter naturellement RUNNING_FLOWING.
    public boolean api_isDeliveryActiveNow() {
        try {
            int[] ds = lcpDeliveryStatus();
            return (ds[1] & DC_DELIVERY_ACTIVE) != 0;
        } catch (Exception e) {
            // Prudence : en cas d'échec de lecture, on ne SAIT PAS si une
            // livraison coule ou non — retourner true fait s'abstenir
            // l'appelant de tout réarmement automatique, plutôt que de
            // risquer un doublon sur un simple échec de lecture ponctuel.
            return true;
        }
    }
    private LcpLink.MachineStatus lcpMachineStatus() throws Exception {
        // ✅ FIX (13 août 2026, demande Paul — "si Field #37 = 2, on n'a pas
        // besoin de GET_MACHINE_STATUS du tout") — confirmé dans la doc
        // officielle Liquid Controls (page 19) : "if the printer if off-line,
        // a two second delay will occur during the Get Machine Status
        // request... If the printer status is not needed, use the Get
        // Delivery Status message." GET_MACHINE_STATUS ne rapporte qu'UNE
        // chose que GET_DELIVERY_STATUS n'a pas : prnStatus. Si
        // TicketRequired(#37)=2 (jamais imprimer), prnStatus n'a plus aucune
        // utilité — l'imprimante ne sera jamais sollicitée. On construit donc
        // la réponse à partir de GET_DELIVERY_STATUS (jamais pénalisé, jamais
        // queueable de façon prolongée) + le dernier devStatus/prnStatus
        // connus en cache, sans jamais toucher au registre pour le statut
        // imprimante. Ce fix couvre TOUS les appelants d'un coup — readFullStatus,
        // clearTicketPendingSafeForAlign, waitTicketPendingClearedOrTimeout,
        // et la lecture forcée de doAlignOrRecoverFull (RESOLVE) — puisque
        // prnStatus n'a de toute façon aucune valeur informative sur ce
        // registre, peu importe le contexte.
        if (isTicketRequiredNeverPrint()) {
            int[] ds = lcpDeliveryStatus();
            int dev = (lastDevStatusKnown >= 0) ? lastDevStatusKnown : 0;
            int prn = (lastPrnStatusKnown >= 0) ? lastPrnStatusKnown : 0;
            return new LcpLink.MachineStatus(0, dev, prn, ds[0], ds[1]);
        }
        return withLcpLock(() -> link.opGetMachineStatus());
    }
    // ✅ CORRIGÉ (21 déc 2026, demande Paul — « il ne connecte plus aussi rapidement ») — export Support 12:04 : le compteur
    // consecutiveRetryishTimeouts n'était remis à zéro que sur une erreur d'un AUTRE type, jamais sur une lecture réussie hors
    // livraison. Les 0x26 de l'initialisation (statut ~toutes les 8 s) s'additionnaient donc même entre des lectures réussies :
    // 4 timeouts entre 11:59:36 et 11:59:52, le 5e à 12:00:07 → shutdown(true) = le programme fermait lui-même un lien vivant
    // (idem 12:00:31→12:00:59), puis diagnostic + BT-RESET + reconnexion. Une réponse valide du registre prouve que le lien est
    // vivant : on remet le compteur à zéro. Une vraie coupure (5 timeouts SANS aucune réponse entre eux) est toujours détectée.
    private byte[] lcpGetField(int field) throws Exception {
        byte[] r = withLcpLock(() -> link.opGetField(field));
        consecutiveRetryishTimeouts = 0;
        busyDepuisMs = 0L;
        if (field == FIELD_GROSS_COUNT) {
            lastGrossBytes = r; lastGrossBytesMs = System.currentTimeMillis();
        } else if (field == FIELD_NET_COUNT && r != null && beI32(r) == 0 && compensationInactive()) {
            return grossCommeNet();
        }
        return r;
    }

    // ✅ AJOUTÉ (21 déc 2026, demande Paul — « je devrais avoir le net affiché, il me donne 0 tandis que le gross est 11.5 ») —
    // preuve console (get 44 = 0x73 = 115, get 45 = 0, 12:25) : le registre n'a PAS de compensation en température (champ #57 = 0
    // « None »). Selon la définition LCP des champs #44/#45, l'afficheur du registre montre alors GrossCount (#44) et NetCount (#45)
    // reste à 0. Sans compensation, le net EST le gross : quand #57 = 0 et que #45 est à 0, la valeur « net » retournée à tout le
    // programme (écran, résultat de livraison, envoi Dataverse) est celle de #44. Si #57 est illisible (-1) ou ≠ 0, rien ne change.
    private volatile byte[] lastGrossBytes = null;
    private volatile long lastGrossBytesMs = 0L;
    private volatile long busyDepuisMs = 0L;
    private volatile long dernierLogBusyMs = 0L;
    private static final long BUSY_MAX_AVANT_ESCALADE_MS = 180_000L;
    private volatile int compTypeCache = -2;
    private volatile long compTypeCacheMs = 0L;
    private volatile boolean compInactiveLogged = false;

    private boolean compensationInactive() {
        long now = System.currentTimeMillis();
        int t = compTypeCache;
        if (t != -2 && now - compTypeCacheMs < (t >= 0 ? 60_000L : 15_000L)) return t == 0;
        try { t = withLcpLock(() -> link.opGetCompensationType()); } catch (Exception e) { t = -1; }
        compTypeCache = t; compTypeCacheMs = System.currentTimeMillis();
        if (t == 0 && !compInactiveLogged) {
            compInactiveLogged = true;
            try { com.pa.lcr.lcp.log.LogBus.api(resolveLcpNode(), "[NET=GROSS] compensation #57 = 0 (None) — le registre n'a pas de net "
                + "compensé (#45 reste à 0) : le net affiché et enregistré est la valeur de #44"); } catch (Exception ignoredLb) {}
        }
        if (t != 0) compInactiveLogged = false;
        return t == 0;
    }

    private byte[] grossCommeNet() throws Exception {
        byte[] g = lastGrossBytes;
        if (g != null && System.currentTimeMillis() - lastGrossBytesMs < 2000L) return g;
        byte[] r = withLcpLock(() -> link.opGetField(FIELD_GROSS_COUNT));
        lastGrossBytes = r; lastGrossBytesMs = System.currentTimeMillis();
        return r;
    }
    // ✅ AJOUTÉ (7 août 2026, demande Paul — "récupérer le firmware du
    // registre... dans le log du support") — passe par le même verrou LCP
    // partagé que toute autre transaction, même patron que les autres
    // wrappers de cette classe.
    public String getFirmwareVersion() throws Exception { return withLcpLock(() -> link.opGetFirmwareVersion()); }
    // ✅ AJOUTÉ (7 août 2026, demande Paul — "donne-moi l'info des deux pour
    // voir s'il y a une différence")
    public String getProductIdRevision() throws Exception { return withLcpLock(() -> link.opGetProductIdRevision()); }
    // ✅ AJOUTÉ (7 août 2026, demande Paul — "réduire la vitesse de
    // transmission entre 19200 et 4800 dans les tests de diagnostic, autant
    // pour BT que USB") — ⚠️ RISQUÉ, diagnostic seulement, voir avertissement
    // complet sur LcpLink.opSetBaud(). L'appelant (RegisterTabFragment) est
    // responsable de reconfigurer le port physique local juste après.
    public void setBaud(int baudIndex) throws Exception { withLcpLockVoid(() -> { link.opSetBaud(baudIndex); return null; }); }

    private void lcpSetField(int field, byte[] value) throws Exception {
        withLcpLockVoid(() -> { link.opSetField(field, value); return null; });
    }

    private void lcpIssueCommand(int cmd) throws Exception {
        withLcpLockVoid(() -> { link.opIssueCommand(cmd); return null; });
    }

    // Champs LCR
    private static final int FIELD_ACTIVE_PRODUCT = 0;
    private static final int FIELD_PRESET_NET = 6;
    private static final int FIELD_DECIMALS = 39;
    private static final int FIELD_GROSS_COUNT = 44;
    private static final int FIELD_NET_COUNT = 45;

    // Champs LCR (API / reporting)
    private static final int FIELD_GROSS_TOTAL = 17;
    private static final int FIELD_NET_TOTAL = 18;
    private static final int FIELD_SALE_NUMBER = 22;  // U32
    private static final int FIELD_TICKET_NUMBER = 23; // U32
    private static final int FIELD_SERIAL_ID = 80;

    // Commands
    private static final int CMD_RUN = 0x00;
    private static final int CMD_END = 0x02;
    private static final int CMD_PRINT_LAST_TICKET = 0x06;

    // Bits delCode (0x28)
    private static final int DC_TICKET_PENDING  = 0x0001;
    private static final int DC_FLOW_ACTIVE     = 0x0004;
    private static final int DC_DELIVERY_ACTIVE = 0x0008;

    // OFF conservateur (détection stagnation)
    private static final long NO_FLOW_CONFIRM_MS = 10_000;

    // START retry
    private static final long START_RETRY_WINDOW_MS = 20_000;
    private static final long START_RETRY_POLL_MS = 200;

    // Ticket loop
    private static final long TICKET_DEVICE_LOOP_MS = 30_000;

    // LIVE backoff
    private static final long LIVE_BASE_MS = 300;
    // ✅ AJOUTÉ (13 août 2026) — cadence du superviseur RUNNING_FLOWING/
    // RUNNING_PAUSED (voir supervisionFuture plus bas).
    private static final long SUPERVISION_INTERVAL_MS = 2_500;
    // ✅ DÉSACTIVÉ TEMPORAIREMENT (13 août 2026, demande Paul — "le tick est
    // embrouillé encore, tu brises l'ensemble") — preuve dans le log de
    // 15h53 : le martelage réel était sur msg=0x23 (GET_MACHINE_STATUS, 24
    // occurrences), alors que supervisionFuture n'appelle que msg=0x28
    // (GET_DELIVERY_STATUS, 2 occurrences, résolu en 238ms sans bloquer
    // personne) — donc les chiffres ne l'incriminent pas directement. Mais
    // par prudence, et pour retirer une variable pendant qu'on trace la
    // vraie source du 0x23 (voir stack trace ajoutée dans LcpLink.sendRecv),
    // on coupe ce superviseur pour l'instant. Remettre à true une fois la
    // vraie cause confirmée et le tick stable en conditions réelles.
    // ✅ RÉACTIVÉ (13 août 2026, demande Paul — "les ticks sont super mais
    // ils ne s'arrêtent plus car il ne valide plus si le net et gross et
    // flowing est en transition off confirmation") — trouvé : requestLiveSample()
    // n'est pas qu'une lecture net/gross, c'est la SEULE méthode qui contient
    // la détection flow-off/flowOffStable, la transition vers RUNNING_PAUSED,
    // et l'auto-terminaison sur preset atteint. Le tick rapide (200ms) ne lit
    // que net/gross — il ne valide jamais l'arrêt du flow. En désactivant
    // supervisionFuture plus tôt aujourd'hui pour régler le doublon avec le
    // poll du deep link, j'ai éteint la SEULE source qui appelait
    // requestLiveSample() automatiquement — plus rien ne validait jamais la
    // transition flow-off, donc RUNNING_FLOWING ne se refermait plus jamais
    // tout seul. Le garde anti-doublon (nextAllowedReadMs) reste actif —
    // seule l'I/O redondante est évitée, pas la logique de validation.
    // ✅ RÉTABLI (13 août 2026, demande Paul — "le chemin a vraiment été
    // brisé pour le running_flowing") — l'option A (tout retirer) était
    // fausse. Preuve par log réel : sans supervisionFuture, TROIS clics
    // TERMINER espacés sur plus de 2 minutes ont été nécessaires avant que
    // la livraison réagisse, et la durée finale (230s) était PIRE que le
    // 94.83s observé avec supervisionFuture actif. Cause : flowOffStable
    // (qui débloque TERMINER et l'auto-terminaison) a besoin de PLUSIEURS
    // appels de requestLiveSample() espacés de NO_FLOW_CONFIRM_MS=10s pour
    // s'accumuler — pollJobUntilDone() seul ne fait jamais progresser ce
    // flag côté DeliveryController, peu importe combien de temps il tourne.
    // Sans un appelant périodique dédié, l'opérateur devient lui-même le
    // seul générateur d'échantillons, un par clic — ingérable. La
    // supervision automatique reste nécessaire ; la vraie consolidation
    // (éliminer la double lecture proprement) reste à faire plus tard,
    // documentée plus bas — pas en la retirant purement et simplement.
    private static final boolean SUPERVISION_ENABLED = true;

    // ✅ Intervalle live tick — configurable selon profil registre
    // LCR-II (19200 baud): 200ms, LC3 (9600 baud): 800ms
    private volatile long liveTickIntervalMs = LIVE_BASE_MS;
    private static final long LIVE_MAX_MS = 2000;
    private static final long LIVE_LOG_THROTTLE_MS = 1000;

    // CONTINUER: fenêtre de grâce 30s
    private static final long CONTINUE_GRACE_MS = 30_000;
    private static final long CONTINUE_DEBOUNCE_MS = 1500;

    // API JobGet throttling
    private static final long API_JOB_MIN_POLL_MS = 900;
    private static final long API_JOB_BACKOFF_ON_FAIL_MS = 1200;

    private final LcpLink link;
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    // ✅ Live tick automatique pendant RUNNING_FLOWING/PAUSED
    // ✅ FIX CRITIQUE (12 août 2026, demande Paul — "le running_flowing ne
    // suit pas pendant, on est loin en criss") — trouvé, lié directement au
    // correctif de réutilisation de session livré plus tôt aujourd'hui
    // (trous #1/#2) : shutdown() (ligne ~1015) appelle
    // liveTickScheduler.shutdownNow() — un ScheduledExecutorService FERMÉ
    // ne peut JAMAIS être réutilisé, tout scheduleWithFixedDelay() futur
    // échoue silencieusement. Avant aujourd'hui, chaque livraison recevait
    // un DeliveryController neuf (scheduler jamais fermé) — mais la
    // réutilisation de session (trous #1/#2) fait maintenant survivre le
    // MÊME contrôleur entre deliveries, et si shutdown() a déjà été
    // appelé une fois dans son cycle de vie, le tick rapide ne peut plus
    // JAMAIS redémarrer pour ce contrôleur, malgré une planification
    // par ailleurs correcte. Retiré "final" pour permettre la recréation
    // — voir ensureLiveTickSchedulerAlive() ci-dessous.
    private volatile java.util.concurrent.ScheduledExecutorService liveTickScheduler =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    private volatile java.util.concurrent.ScheduledFuture<?> liveTickFuture = null;
    // ✅ AJOUTÉ (13 août 2026) — future du superviseur (voir SUPERVISION_INTERVAL_MS).
    private volatile java.util.concurrent.ScheduledFuture<?> supervisionFuture = null;
    // ✅ CORRIGÉ (26 août 2026, demande Paul — "j'ai encore du lag" — trouvé
    // avec certitude, en lisant le code : liveTickScheduler est MONO-THREAD.
    // Le tick rapide (~100-350ms) ET le superviseur (2500ms, appelant
    // requestLiveSample() — la version LENTE, pas la rapide) tournaient
    // TOUS LES DEUX dessus. Comme un seul thread ne peut jamais exécuter
    // les deux en même temps, chaque cycle du superviseur retardait
    // mécaniquement le tick rapide pendant toute sa propre durée
    // (jusqu'à ~3-4s selon le commentaire du 13 août, qui avait déjà
    // identifié et accepté ce compromis à l'époque). Superviseur déplacé
    // sur son propre exécuteur séparé — ne bloque plus jamais le tick
    // rapide, peu importe combien de temps il prend.
    private volatile java.util.concurrent.ScheduledExecutorService supervisionScheduler =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    private void ensureSupervisionSchedulerAlive() {
        if (supervisionScheduler.isShutdown() || supervisionScheduler.isTerminated()) {
            supervisionScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
            supervisionFuture = null;
        }
    }
    // ✅ AJOUTÉ (23 sept 2026, demande Paul — "une validation à la même
    // fréquence que le live tick pendant le paused, nous verrons
    // rapidement que nous sommes revenus au live tick") — exécuteur
    // COMPLÈTEMENT SÉPARÉ, dédié uniquement à RUNNING_PAUSED, jamais
    // partagé avec liveTickScheduler/supervisionScheduler — même leçon
    // que le 26 août (un exécuteur partagé entre deux jobs périodiques
    // crée du lag mesurable pour l'un ou l'autre). Ne tourne jamais en
    // même temps que liveTickFuture — les deux s'excluent
    // structurellement selon l'état (voir setState()), donc aucun
    // risque d'affecter le vrai live tick.
    private volatile java.util.concurrent.ScheduledExecutorService pauseTickScheduler =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    private volatile java.util.concurrent.ScheduledFuture<?> pauseTickFuture = null;
    private volatile double pauseTickBaselineNet = -1;
    private void ensurePauseTickSchedulerAlive() {
        if (pauseTickScheduler.isShutdown() || pauseTickScheduler.isTerminated()) {
            pauseTickScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
            pauseTickFuture = null;
        }
    }
    private Listener listener;

    /** ✅ AJOUTÉ (12 août 2026) — recrée le planificateur s'il a été fermé
     *  par un shutdown() précédent sur ce même contrôleur (réutilisation de
     *  session). Appelé juste avant toute tentative de planification du
     *  tick rapide. */
    private void ensureLiveTickSchedulerAlive() {
        if (liveTickScheduler.isShutdown() || liveTickScheduler.isTerminated()) {
            liveTickScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
            liveTickFuture = null; // l'ancien future appartient à l'ancien scheduler — invalide ici
        }
    }

    private volatile DeliveryState state = DeliveryState.DISCONNECTED;
    private volatile int cachedDigits = -1;
    // ✅ AJOUTÉ (12 août 2026, demande Paul — "le scan produit prend un
    // temps énorme et même lagué, avant c'était très rapide 1s pas plus")
    // — trouvé : le scan (depuis le 11 août) prend un verrou COURT et
    // séparé par produit (16 fois), exprès pour laisser le reste de l'app
    // s'intercaler entre chaque lecture — mais ça expose maintenant le
    // scan à une vraie contention avec le keep-alive périodique, qui
    // tourne plus activement depuis les correctifs d'aujourd'hui (tick
    // live et martèlement getOrCreate réparés). Ce drapeau permet au
    // keep-alive de sauter son propre tour pendant qu'un scan est
    // réellement en cours, plutôt que de se battre pour le même verrou
    // partagé à chaque produit.
    public volatile boolean scanInProgress = false;
    // ✅ AJOUTÉ (14 août 2026, demande Paul — "il faut trouver pourquoi ça
    // reste bloqué" — CUSTOM_PRINT/REPRINT) — même principe que
    // scanInProgress ci-dessus. Trouvé par trace TX/RX réelle : le
    // keep-alive de NodeScheduler (GET_MACHINE_STATUS, actif pendant
    // CONNECTED) tourne EN PARALLÈLE d'une impression en cours, se battant
    // pour le même verrou partagé — chaque ligne imprimée devait attendre
    // derrière une boucle de sondage 0x7D qui pouvait durer très
    // longtemps. Les lignes finissaient par réussir (rc=0x00 confirmé
    // dans la trace), mais l'attente donnait l'impression que rien ne se
    // passait. Public — accessible depuis le bouton "Vérifier
    // l'imprimante" à venir dans Configure, et depuis n'importe quel appel
    // externe qui a besoin de savoir qu'une impression est en cours.
    public volatile boolean printInProgress = false;

    
 // ✅ Cache du dernier NUM reçu via API (numero_livraison) pour reconstruire delivery_uid côté UI
 private volatile String lastNumeroLivraison = null;
    // ✅ AJOUTÉ (12 août 2026, demande Paul — "oui pas utilisé autrement")
    // — cache pour readTicketNo23() : le champ #23 (et son repli #22) ne
    // change JAMAIS pendant qu'une livraison coule, seulement au début
    // d'une NOUVELLE livraison — mais était relu par une vraie
    // communication LCP à chaque cycle de statut (~2.5s), sans raison.
    // Invalidé explicitement au vrai point de démarrage d'une nouvelle
    // livraison (voir plus bas, api_deliveryOneShotStart), jamais par un
    // simple minuteur.
    private volatile String cachedTicketNo23 = null;
    // ✅ AJOUTÉ (11 août 2026, demande Paul — "si on a l'option 2 [jamais
    // imprimer], on doit ignorer ce statut d'impression") — mis en cache
    // pour éviter de relire Field #37 à chaque appel. -1 = jamais lu,
    // sinon la vraie valeur (0/1/2) une fois connue pour cette session.
    private volatile int cachedTicketRequired = -1;
    // ✅ AJOUTÉ (11 août 2026, demande Paul — "cherche pourquoi ça nous
    // revient dans le tab") — [STATUS]/[STATUS-HEX] se réaffichait de façon
    // inconditionnelle à CHAQUE cycle, même quand rien n'avait changé
    // (confirmé sur 6+ minutes consécutives dans une BD réelle : même
    // dev/prn/ds/dc, répété sans arrêt). -1 = jamais logué encore, sinon
    // les dernières valeurs affichées avec succès.
    private volatile int lastLoggedStatusDev = -1;
    private volatile int lastLoggedStatusPrn = -1;
    private volatile int lastLoggedStatusDs = -1;
    private volatile int lastLoggedStatusDc = -1;

    // ✅ Cumul logiciel — survit à travers plusieurs resets diagnostic dans la
    // MÊME livraison. Chaque reset remet le compteur du REGISTRE à zéro, mais on
    // ne doit jamais perdre le volume déjà livré dans les segments précédents
    // (avant chaque retour d'air). Remis à zéro uniquement au démarrage d'une
    // NOUVELLE livraison (api_deliveryOneShotStart), pas à chaque reset.
    private volatile double cumulativeCorrectedNetL = 0.0;
    private volatile double cumulativeCorrectedGrossL = 0.0;
    private volatile int pulserResetCount = 0;

    public double getCumulativeCorrectedNetL()   { return cumulativeCorrectedNetL; }
    public double getCumulativeCorrectedGrossL() { return cumulativeCorrectedGrossL; }
    public int    getPulserResetCount()          { return pulserResetCount; }


 /**
  * Permet aux flux manuels (ex: bouton C) de renseigner le numero_livraison
  * pour que onTicketInfo() puisse reconstruire delivery_uid correctement.
  * Sans effet sur api_deliveryOneShotStart() qui le fait déjà automatiquement.
  */
 public void setNumeroLivraison(String numeroLivraison) {
     if (numeroLivraison != null && !numeroLivraison.trim().isEmpty()) {
         lastNumeroLivraison = numeroLivraison.trim();
     }
 }

 // ✅ Media actif (usb/bt) - best-effort (déduit du transport si non fixé)
 private volatile String activeMedia = null;

 // ===== Livraison métier (auto-clôture) =====
     private volatile boolean deliveryInProgress = false;
    // ✅ AJOUTÉ (28 août 2026, demande Paul — "le _ est le 128") — signale
    // que la transition RUNNING_FLOWING→CONNECTED à venir provient d'une
    // annulation EXPLICITE (forceEndSync/CMD_END), pas d'une vraie fin
    // naturelle (preset atteint). onDeliveryFinishedIfNeeded("FSM") en
    // tient compte pour ne pas déclencher son propre backup automatique
    // (onDeliveryFinished→retournerAuWorkOrder) en parallèle du code
    // d'annulation dédié (proceedWithAnnulation), qui gère déjà
    // entièrement ce cas — évite la double écriture et la corruption du
    // ticket_no (lu depuis l'écran, potentiellement périmé) déjà
    // confirmées dans les JSON de backup.
    private volatile boolean dernierArretEstAnnulation = false;
    // ✅ Référence post-livraison pour détection fuite vanne (seuil 0.5L)
    public volatile double  netAtDeliveryEnd   = -1.0;
    public volatile double  grossAtDeliveryEnd = -1.0;
    public volatile String  ticketNoAtEnd      = null; private volatile Long currentDeliveryAttemptId = null;
    // ✅ AJOUTÉ (27 août 2026, demande Paul — "afficher le sales_number...
    // et souligner lequel est utilisé, comme ça le Support ne cherchera
    // pas la source") — vrai à chaque fois que la dernière lecture de
    // ticket a dû retomber sur sale_number (Field #23=0). Exposé via
    // getter pour que le tab sache directement quoi souligner, sans avoir
    // à comparer les deux valeurs lui-même.
    // ✅ CORRIGÉ (21 oct 2026, demande Paul — "la règle du souligné devrait déjà être présent") — vrai PAR DÉFAUT :
    // la règle du registre est ticket_number = sale_number tant qu'aucune lecture n'a trouvé un #23 réellement
    // non nul (impression). Faux par défaut, un nouveau contrôleur (après dépairage/reconnexion) faisait souligner
    // "Ticket Number" et afficher lastKnownTicketNo (périmé) tant qu'aucune lecture n'avait traversé le repli.
    public volatile boolean dernierTicketEstSaleNumberFallback = true;
    // ✅ AJOUTÉ (4 sept 2026, demande Paul — "si on a une erreur là, le
    // reste ne peut pas continuer") — true seulement si le dernier appel
    // à readTicketNo23() (via requestStatus) a vraiment réussi, sans
    // exception LCP. Permet à registreOk (INIT 1/7) de vraiment vérifier
    // le succès de cette lecture, pas seulement l'état de connexion.
    public volatile boolean dernierTicketReadReussi = false;
    public boolean isDernierTicketReadReussi() { return dernierTicketReadReussi; }
    public boolean isDernierTicketSaleNumberFallback() { return dernierTicketEstSaleNumberFallback; }
 private volatile long deliveryStartMs = 0L;
// LIVE
    private volatile boolean flowOffStable = false;
    // ✅ AJOUTÉ (28 août 2026, demande Paul — "tu es supposé valider avant
    // même de me donner quoi que ce soit") — audit complet suite au bug UI
    // bloquée sur CONNECTÉ : trouvé que requestLiveSample() flippe l'état
    // à CONNECTED sur une SEULE lecture "active=false", et que
    // DeepLinkHandler.pollJobUntilDone() traite ensuite ce même flip comme
    // "livraison terminée, preset atteint" — appelant logDeliveryEnd() +
    // onDeliveryEnded() alors que le registre coule peut-être toujours
    // réellement. Une seule trame BT corrompue/glitch suffisait à
    // déclencher une fausse fin de livraison complète, pas juste un bug
    // d'affichage. Compteur de confirmation : exige N lectures FRAÎCHES
    // consécutives montrant active=false avant d'agir — filtre un glitch
    // isolé, sans retarder une vraie fin de plus de ~2 cycles superviseur
    // (2×2.5s = 5s, cohérent avec NO_FLOW_CONFIRM_MS déjà utilisé ailleurs
    // pour la même classe de décision).
    private volatile int consecutiveInactiveReads = 0;
    private static final int INACTIVE_CONFIRM_COUNT = 2;
    // ✅ AJOUTÉ (28 août 2026, demande Paul — "le tick n'est toujours pas
    // régulier... 350-470ms au lieu de ~200-250ms") — lire delStatus/
    // delCode à CHAQUE cycle (fix précédent) corrige bien la sécurité mais
    // coûte une 3e lecture physique par tick, ralentissant net/gross qui
    // n'ont pas besoin de ça. delStatus/delCode n'ont besoin d'être frais
    // que par rapport à la cadence du SUPERVISEUR (2.5s), pas à celle du
    // tick rapide (~250-350ms) — 1 lecture sur 3 (~750-1000ms) reste très
    // en dessous de ce seuil, tout en libérant 2 cycles sur 3 pour
    // retrouver la cadence net/gross d'avant.
    private volatile int fastTickCycleCount = 0;
    private static final int DELSTATUS_READ_EVERY_N_TICKS = 3;
    // ✅ AJOUTÉ (28 août 2026) — voir ApiJob.notActiveSinceMs. 2000ms de
    // "not active" continu requis avant que api_deliveryJobGet() ne
    // finalise une livraison — couvre 2-3 cycles de rafraîchissement du
    // cache (~750-1000ms chacun), donc plusieurs échantillons physiques
    // réellement distincts, pas juste des appels répétés sur la même
    // valeur figée.
    private static final long INACTIVE_CONFIRM_MS_JOB = 2000L;
    private volatile boolean sawFlowOnOnce = false;
    // ✅ 12 nov 2026 (demande Paul — vidéo 11h47 : après un redémarrage de l'apk ou une reconnexion en plein RUNNING_FLOWING, le tab
    // alternait sans fin FLOW ON / « Flow OFF - waiting progression », net figé, sans jamais passer en pause) — une NOUVELLE instance
    // n'a jamais vu de débit (sawFlowOnOnce=false) : la pause n'était alors jamais confirmée. Le registre sait pourtant le dire :
    // livraison active (bit 0x0008), débit inactif (bit 0x0004) et volume déjà livré > 0. Après REPRISE_PAUSE_READS lectures
    // consécutives de cet état (et au moins REPRISE_PAUSE_MIN_MS), la pause est confirmée par le chemin normal. Un nouveau départ
    // (volume 0) n'est jamais concerné.
    private int reprisePauseReads = 0;
    private long reprisePauseSinceMs = 0L;
    private static final int  REPRISE_PAUSE_READS  = 3;
    private static final long REPRISE_PAUSE_MIN_MS = 4000L;
    private volatile long flowOffStartMs = 0L;
    private volatile long lastCountsChangeMs = 0L;
    private volatile int lastGrossRaw = -1;
    private volatile int lastNetRaw = -1;
    private volatile boolean stopped = false;
    private volatile boolean txRxEnabled = false;
    // ✅ AJOUTÉ (13 août 2026, demande Paul — "rien a sorti") — trouvé : les
    // trames TX/RX du tick live (inLiveSample) étaient TOUJOURS supprimées
    // du log (ligne ~953), même avec "Afficher TX/RX" activé — exactement
    // la fenêtre qu'il fallait observer pour diagnostiquer le lag du tick.
    // Interrupteur séparé, désactivé par défaut (comportement normal
    // inchangé — le tick à 200ms inonderait sinon le log en usage
    // quotidien), à activer explicitement seulement pour ce diagnostic
    // précis via setLiveSampleTraceEnabled(true).
    private volatile boolean liveSampleTraceEnabled = false;

    public void setLiveSampleTraceEnabled(boolean enabled) {
        liveSampleTraceEnabled = enabled;
        emitLog("[LOG] Trace TX/RX du tick live " + (enabled ? "ON (diagnostic)" : "OFF (normal)"));
    }

    private volatile boolean logTsEnabled = false;
    private volatile long lastResyncMs = 0L;
    // ✅ FIX (la vraie cause du "aucune réaction du diagnostic") : rien ne
    // comptait les timeouts "Timeout waiting LCP response" consécutifs — le
    // code faisait juste softResync() à l'infini, sans JAMAIS escalader vers
    // shutdown(true) (le seul chemin qui notifie l'UI d'une vraie
    // déconnexion). Une vraie déconnexion physique produit ce timeout en
    // boucle indéfiniment — sans compteur, l'app ne pouvait jamais s'en
    // rendre compte elle-même.
    private volatile int consecutiveRetryishTimeouts = 0;
    private volatile long lastRetryishTimeoutMs = 0L;   // ✅ 12 nov 2026 — fenêtre de comptage des timeouts consécutifs
    private static final int MAX_CONSECUTIVE_RETRYISH_TIMEOUTS = 5;

    // Pas de chevauchement LIVE
    private final AtomicBoolean liveInFlight = new AtomicBoolean(false);
    private final ThreadLocal<Boolean> inLiveSample = new ThreadLocal<>();
    // ✅ AJOUTÉ (14 août 2026, demande Paul — "je ne sais pas si c'est le
    // retour du registre qui est lent ou le UI") — publishTickIfChanged()
    // ne rappelle onLiveStatus() QUE si une valeur change. Tant que le
    // débit reste à zéro (en attente d'ouverture de la vanne), rien ne
    // confirme visuellement que la dernière lecture au registre vient de
    // réussir — un tick qui fonctionne et un tick mort ont l'air
    // identiques à l'écran. Battement de cœur périodique, indépendant du
    // changement de valeur, pour lever le doute.
    private volatile long lastHeartbeatMs = 0L;
    private static final long HEARTBEAT_INTERVAL_MS = 2_000;

    // Ticket pending: anti-réimpression
    private final java.util.concurrent.atomic.AtomicBoolean ticketPrintInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile long ticketPrintStartMs = 0L;

    // Backoff state
    private volatile long liveBackoffMs = LIVE_BASE_MS;
    private volatile long liveNextAllowedMs = 0L;
    private volatile long liveLastSkipLogMs = 0L;
    // ✅ FIX (2e chemin trouvé, même défaut que handleIoFailure) : le tick live
    // principal (GET_DELIVERY_STATUS, ~300ms) utilise SON PROPRE mécanisme de
    // récupération douce (liveSoftSkip/liveBackoffStep), complètement séparé
    // de handleIoFailure — et lui non plus n'escaladait JAMAIS vers une vraie
    // déconnexion. Sur une coupure physique réelle, ce tick continue de
    // "soft-skip" indéfiniment (backoff exponentiel plafonné, mais jamais
    // d'abandon), donc l'UI ne reçoit jamais de notification de déconnexion.
    private volatile int consecutiveLiveSoftSkips = 0;
    private static final int MAX_CONSECUTIVE_LIVE_SOFT_SKIPS = 8;

    // Grâce 30s après Continuer
    private volatile long continueGraceUntilMs = 0L;
    private volatile long lastContinueClickMs = 0L;

    private static final ThreadLocal<SimpleDateFormat> IO_DF =
            ThreadLocal.withInitial(() -> new SimpleDateFormat("HH:mm:ss.SSS", Locale.CANADA_FRENCH));

    // =========================================================
    // ✅ B+ TickBus (change-driven) : net/gross OR dev/prn OR delStatus/delCode OR state
    // =========================================================
    private static final class LastTick {
        final long seq;
        final long tsMs;

        final double net;
        final double gross;

        final int devStatus;
        final int prnStatus;
        final int delStatus;
        final int delCode;

        final String stateName; // DeliveryState.name()

        LastTick(long seq, long tsMs, double net, double gross,
                 int devStatus, int prnStatus, int delStatus, int delCode,
                 String stateName) {
            this.seq = seq;
            this.tsMs = tsMs;
            this.net = net;
            this.gross = gross;
            this.devStatus = devStatus;
            this.prnStatus = prnStatus;
            this.delStatus = delStatus;
            this.delCode = delCode;
            this.stateName = stateName;
        }
    }

    // seq monotone: incrémenté uniquement sur changement
    private final java.util.concurrent.atomic.AtomicLong tickSeq =
            new java.util.concurrent.atomic.AtomicLong(0);

    // dernier tick publié
    private volatile LastTick lastTick = null;

    // ✅ AJOUTÉ (26 août 2026, demande Paul — "pendant le live tick on a un
    // rafraîchissement peux-tu me le trouver") — trouvé :
    // RegisterTabFragment.refreshDelCodeFromTickSnapshotThrottled() rappelait
    // api_tickSnapshot() toutes les 800ms pendant RUNNING_FLOWING — une
    // vraie requête réseau séparée et redondante, alors que lastTick
    // (ci-dessus) garde déjà la dernière valeur en mémoire, mise à jour à
    // chaque vrai changement. Getter léger, aucun appel LCP, juste une
    // lecture de champ déjà en cache.
    public int getLastDelCode() {
        LastTick t = lastTick;
        return t != null ? t.delCode : 0;
    }

    /** ✅ AJOUTÉ (21 déc 2026, demande Paul — « ticket en attente OUI/NON dans la bande bleue ») — bit « ticket en attente »
     *  (delCode 0x0001) du dernier tick, SANS appel LCP : 1 = oui, 0 = non, -1 = inconnu (aucun tick ou delCode illisible). */
    public int getTicketPendingConnu() {
        LastTick t = lastTick;
        if (t == null || t.delCode < 0) return -1;
        return (t.delCode & DC_TICKET_PENDING) != 0 ? 1 : 0;
    }

    /** ✅ AJOUTÉ (17 nov 2026) — dernier delStatus connu (0 si aucun tick). */
    public int getLastDelStatus() {
        LastTick t = lastTick;
        return t != null ? t.delStatus : 0;
    }

    // 🪦 CODE MORT — CANDIDAT (4 sept 2026, demande Paul — "marque-les
    // comme mort, on fera une tâche de repérage systématique de tout le
    // code mort de l'apk plus tard") — ajoutées pour une deuxième
    // tentative de correction (lire un cache en mémoire), elle-même
    // abandonnée : après un vrai "quit" de l'app, ce cache est de toute
    // façon vide (nouvelle instance de controller). La vraie correction
    // ne lit plus jamais net/gross à un instant arbitraire —
    // tenterFinalisationLivraisonOrpheline() reprend maintenant le vrai
    // suivi (pollJobUntilDone). Plus jamais appelées nulle part.
    public double getLastTickNet() {
        LastTick t = lastTick;
        return t != null ? t.net : 0.0;
    }

    public double getLastTickGross() {
        LastTick t = lastTick;
        return t != null ? t.gross : 0.0;
    }

    // lock de synchronisation pour long-poll API (wait/notify)
    private final Object tickLock = new Object();

    // tolérance changement (litres) -> évite faux changements dûs au float
    private static final double TICK_EPS = 0.0005; // 0.5 mL si unité=L

    // dernier dev/prn connu (mis à jour quand on lit machine status)
    private volatile int lastDevStatusKnown = -1;
    private volatile int lastPrnStatusKnown = -1;

    private static boolean changed(double a, double b) {
        return Math.abs(a - b) > TICK_EPS;
    }

    private boolean tickChanged(LastTick prev,
                                double net, double gross,
                                int devStatus, int prnStatus,
                                int delStatus, int delCode,
                                DeliveryState st) {
        if (prev == null) return true;
        if (changed(prev.net, net)) return true;
        if (changed(prev.gross, gross)) return true;
        if (prev.devStatus != devStatus) return true;
        if (prev.prnStatus != prnStatus) return true;
        if (prev.delStatus != delStatus) return true;
        if (prev.delCode != delCode) return true;

        String sn = (st == null) ? "null" : st.name();
        return !sn.equals(prev.stateName);
    }

    /**
     * Publie un tick si (B+) net/gross OU dev/prn OU delStatus/delCode OU state change.
     *
     * devStatus/prnStatus : si on passe -1, on réutilise le dernier connu (ou le prev).
     */
    private void publishTickIfChanged(double net, double gross,
                                      int devStatus, int prnStatus,
                                      int delStatus, int delCode,
                                      DeliveryState st) {

        LastTick prev = lastTick;

        // ÉTAPE 3 — le registre a-t-il VRAIMENT démarré la livraison après CMD_RUN ?
        // Seul signe fiable : le bit "livraison active" (0x08). Le net/gross lu juste
        // après le RUN est un reliquat de la livraison précédente (jusqu'à ~3 s) et
        // l'état RUNNING_FLOWING est posé par l'APK dès l'envoi du RUN : aucun des deux
        // ne prouve que le registre a démarré.
        if (runJobIdSuivi != null && !runDemarrageVu && delCode >= 0
                && (delCode & DC_DELIVERY_ACTIVE) != 0) {
            runDemarrageVu = true;
            try {
                com.pa.lcr.lcp.log.LogBus.api(resolveLcpNode(), String.format(
                    "[ÉTAPE 3/5 DÉMARRÉE] le registre a démarré la livraison (+%d ms après CMD_RUN, ds=0x%04X dc=0x%04X) — jobId=%s",
                    System.currentTimeMillis() - runEnvoyeMs, Math.max(delStatus, 0), delCode, runJobIdSuivi));
            } catch (Throwable ignoredEtape3) {}
        }

        // Normaliser dev/prn si inconnus
        if (devStatus < 0) {
            if (prev != null) devStatus = prev.devStatus;
            else if (lastDevStatusKnown >= 0) devStatus = lastDevStatusKnown;
            else devStatus = 0;
        }
        if (prnStatus < 0) {
            if (prev != null) prnStatus = prev.prnStatus;
            else if (lastPrnStatusKnown >= 0) prnStatus = lastPrnStatusKnown;
            else prnStatus = 0;
        }

        if (!tickChanged(prev, net, gross, devStatus, prnStatus, delStatus, delCode, st)) return;

        long seq = tickSeq.incrementAndGet();
        long now = System.currentTimeMillis();

        LastTick t = new LastTick(
                seq, now,
                net, gross,
                devStatus, prnStatus,
                delStatus, delCode,
                (st == null) ? "null" : st.name()
        );

        lastTick = t;

        // réveiller tout long-poll API en attente
        synchronized (tickLock) {
            tickLock.notifyAll();
        }
    }

    private JSONObject buildTickJsonSnapshot() {
        LastTick t = lastTick;
        JSONObject d = new JSONObject();
        if (t == null) {
            safeJsonPut(d, "has_tick", 0);
            safeJsonPut(d, "seq", 0);
            return d;
        }
        safeJsonPut(d, "has_tick", 1);
        safeJsonPut(d, "seq", t.seq);
        safeJsonPut(d, "ts_ms", t.tsMs);
        safeJsonPut(d, "tick_age_ms", Math.max(0L, System.currentTimeMillis() - t.tsMs));
        safeJsonPut(d, "net", t.net);
        safeJsonPut(d, "gross", t.gross);
        safeJsonPut(d, "devStatus", t.devStatus);
        safeJsonPut(d, "prnStatus", t.prnStatus);
        safeJsonPut(d, "delStatus", t.delStatus);
        safeJsonPut(d, "delCode", t.delCode);
        safeJsonPut(d, "state", t.stateName);
        // ✅ jobId dans le tick pour FieldService
        if (lastActiveJobId != null) safeJsonPut(d, "jobId", lastActiveJobId);
        return d;
    }

    /** API: snapshot immédiat (cache-only). */
    public ApiResult api_tickSnapshot() {
        JSONObject d = buildTickJsonSnapshot();
        safeJsonPut(d, "changed", 1);
        safeJsonPut(d, "timeout", 0);
        return ApiResult.ok("Tick: 1 - SNAPSHOT", d);
    }

    /**
     * API: long-poll (cache-only).
     * sinceSeq: dernière séquence vue par le client.
     * waitMs: max attente serveur (ex: 25000). Clamp à [0..30000].
     */
    public ApiResult api_tickWait(long sinceSeq, long waitMs) {
        if (waitMs <= 0) waitMs = 25_000;
        if (waitMs > 30_000) waitMs = 30_000;

        long deadline = System.currentTimeMillis() + waitMs;

        // 1) réponse immédiate si tick déjà plus récent
        LastTick cur = lastTick;
        if (cur != null && cur.seq > sinceSeq) {
            JSONObject d = buildTickJsonSnapshot();
            safeJsonPut(d, "changed", 1);
            safeJsonPut(d, "timeout", 0);
            safeJsonPut(d, "since_seq", sinceSeq);
            return ApiResult.ok("Tick: 1 - CHANGED", d);
        }

        // 2) attente bloquante (sans LCP IO)
        synchronized (tickLock) {
            while (System.currentTimeMillis() < deadline) {
                try {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) break;
                    tickLock.wait(Math.min(left, 1000));
                } catch (InterruptedException ignored) {
                    break;
                }

                LastTick t = lastTick;
                if (t != null && t.seq > sinceSeq) {
                    JSONObject d = buildTickJsonSnapshot();
                    safeJsonPut(d, "changed", 1);
                    safeJsonPut(d, "timeout", 0);
                    safeJsonPut(d, "since_seq", sinceSeq);
                    return ApiResult.ok("Tick: 1 - CHANGED", d);
                }
            }
        }

        // 3) timeout -> retourne snapshot courant (ou empty), marqué timeout
        JSONObject d = buildTickJsonSnapshot();
        safeJsonPut(d, "changed", 0);
        safeJsonPut(d, "timeout", 1);
        safeJsonPut(d, "wait_ms", waitMs);
        safeJsonPut(d, "since_seq", sinceSeq);
        return ApiResult.ok("Tick: 0 - TIMEOUT", d);
    }

    // =========================
    // API-Face (jobs + cache)
    // =========================
    private static final class ApiJob {
        final String id;
        final long startedAtMs;

        volatile boolean done = false;
        volatile String state; // PENDING/RUNNING/DONE/ERROR
        // ✅ AJOUTÉ (25 sept 2026, demande Paul — investigation d'une
        // vraie course confirmée par log réel : après ANNULER,
        // "[LIVRAISON] terminée (preset atteint), validée" se
        // déclenchait quand même pour le MÊME jobId qu'on venait
        // d'annuler, suivi d'un push Dataverse normal — cancelInProgress
        // (RegisterTabFragment) ne protège que l'écouteur d'état du
        // Fragment lui-même, jamais pollJobUntilDone (DeepLinkHandler),
        // une boucle complètement séparée qui continue de tourner sans
        // savoir que le chauffeur vient d'annuler). Drapeau partagé,
        // visible des deux côtés via apiJobs (déjà static).
        volatile boolean cancelledByOperator = false;
        volatile String err;
        // ✅ (4 août 2026) — dernier pause_reason déjà loggué, pour n'émettre
        // un événement visible que sur CHANGEMENT (le poll tourne toutes les
        // ~100-900ms — logguer à chaque poll serait du bruit pur).
        volatile String lastLoggedPauseReason;

        // trace attempt id (SQLite)
        volatile long attemptId = 0L;

        // Contexte
        volatile String numeroLivraison;
        volatile String deliveryUid;
        volatile String compartment;
        volatile int productNumber;

        
 // Media utilisé pour ce job (usb/bt)
 volatile String media;
// Preset
        volatile double presetNetL_requested;
        volatile double presetNetL_applied;
        volatile long presetRawU32;
        volatile int decimals;

        // Identifiants registre
        volatile String saleNo;   // #22 U32
        volatile String ticketNo; // #23 U32
        volatile String serialId; // #80

        // ✅ AJOUTÉ (24 août 2026, demande Paul — "ajouter le type de
        // produit et la description et le code produit") — mis en cache
        // sur le job (comme ticketNo/saleNo au-dessus), lu UNE seule fois
        // par livraison — api_deliveryJobGet() peut être sondée jusqu'à
        // 600 fois, pas question de relire ces 3 champs à chaque cycle.
        volatile String activeProductDescription;
        volatile String activeProductCode;
        volatile Integer activeProductType;

        // Timing
        volatile long startMs = 0L;
        volatile long endMs = 0L;

        // Baseline flags
        volatile boolean sawDeliveryActiveOnce = false;
        volatile boolean baselineCaptured = false;
        volatile int grossStartRaw = 0;
        volatile int netStartRaw = 0;
        // ✅ AJOUTÉ (28 août 2026, demande Paul — "tu es certain que
        // ailleurs il n'y a rien d'autre???") — trouvé en re-vérifiant :
        // le déclencheur "DONE" à la ligne ~4972 (!deliveryActive &&
        // sawDeliveryActiveOnce) lit deliveryActive depuis le MÊME cache
        // (lastTick, via cacheTick) que celui protégé par
        // consecutiveInactiveReads dans requestLiveSample() — mais ce
        // déclencheur-ci est un chemin COMPLÈTEMENT SÉPARÉ, jamais couvert
        // par cette protection. Une seule lecture cache stale/glitchée ici
        // pouvait finaliser toute la livraison (impression, DONE) sans la
        // moindre confirmation — pire que le bug corrigé hier, puisque ce
        // chemin agit direct sur l'impression/la fin, pas juste l'UI.
        // Debounce basé sur le temps écoulé réel (pas un simple compteur
        // d'appels) — robuste peu importe la cadence de rafraîchissement
        // du cache (1 cycle sur 3 du tick rapide, ~750-1000ms) face à la
        // cadence de poll de cette méthode (~1Hz) : 0 = pas en cours de
        // confirmation, sinon horodatage du DÉBUT de la période "inactif".
        volatile long notActiveSinceMs = 0L;

        // End
        volatile int grossEndRaw = 0;
        volatile int netEndRaw = 0;

        // =========================
        // DISPLAY tick (delivery counters #44/#45 - register UI path)
        // =========================
        volatile long displayTickMs = 0L;
        volatile long displayTickSeq = 0L;
        volatile int displayGrossRaw = 0; // #44
        volatile int displayNetRaw   = 0; // #45
        volatile double displayGrossL = 0.0;
        volatile double displayNetL   = 0.0;


        // Totaux
        volatile int grossTotalRaw = 0;
        volatile int netTotalRaw = 0;

        // Pause tracking
        volatile int lastGrossSeen = Integer.MIN_VALUE;
        volatile int lastNetSeen = Integer.MIN_VALUE;
        volatile long lastCountsChangeMs = 0L;
        volatile boolean sawFlowOnOnceJob = false;
        volatile long continueGraceUntilMs = 0L;

        // JobGet throttling
        volatile long nextAllowedReadMs = 0L;
        volatile JSONObject lastOkData = null;
        volatile String lastOkMsg = null;

        ApiJob(String id) {
            this.id = id;
            this.startedAtMs = System.currentTimeMillis();
            this.state = "PENDING";
        }
    }

    // ✅ Global job registry: survive controller rebind/recreate (prevents JOB_NOT_FOUND after DONE)
    private static final Map<String, ApiJob> apiJobs = new ConcurrentHashMap<>();
    private volatile String lastActiveJobId = null; // ✅ dernier jobId actif
    // ✅ AJOUTÉ (27 août 2026, demande Paul — "tu peux corriger ça") — getter/
    // setter publics dédiés au transfert d'état lors d'un remplacement de
    // contrôleur (changement de génération de transport pendant une
    // livraison active). Voir RegisterSessionManager.getOrCreate().
    public String getLastActiveJobId() { return lastActiveJobId; }
    public void adopterJobIdTransfere(String jobId) { this.lastActiveJobId = jobId; }
    // ✅ AJOUTÉ (idem) — permet à RegisterSessionManager de forcer l'état
    // initial du nouveau contrôleur si l'ancien était activement en train
    // de couler, pour éviter le message trompeur "aucune livraison en
    // cours" pendant que le nouveau contrôleur se stabilise.
    public void adopterEtatTransfere(DeliveryState etatTransfere) {
        if (etatTransfere == DeliveryState.RUNNING_FLOWING || etatTransfere == DeliveryState.RUNNING_PAUSED) {
            this.state = etatTransfere;
        }
    }
    // ✅ AJOUTÉ (27 août 2026, demande Paul — "le registre montre 11,5 au
    // lieu de 1.15" — trouvé, en lien direct avec le remplacement de
    // contrôleur déjà corrigé) — cachedDigits ne se lit qu'UNE FOIS, mise
    // en cache pour la vie du contrôleur. Un nouveau contrôleur (créé lors
    // d'un remplacement pendant une reconnexion) repart à -1 et doit
    // RELIRE les décimales depuis le registre — exactement au moment le
    // moins fiable pour une communication propre (BT en pleine
    // reconnexion). Si cette relecture retourne la mauvaise valeur
    // (ex: 2 au lieu de 1), l'échelle devient 100 au lieu de 10 — un
    // facteur 10 exact sur tous les net/gross affichés ensuite. Transfère
    // maintenant la valeur déjà connue et fiable de l'ancien contrôleur,
    // au lieu de risquer une nouvelle lecture pendant l'instabilité.
    public int getCachedDigitsPourTransfert() { return cachedDigits; }
    public void adopterDigitsTransferes(int digitsTransferes) {
        if (digitsTransferes >= 0 && digitsTransferes <= 6) {
            this.cachedDigits = digitsTransferes;
        }
    }
    
    public DeliveryController(LcpLink link) {
        this.link = link;
        // ✅ Adapter l'intervalle live tick au profil du registre (LCR-II vs LC3)
        this.liveTickIntervalMs = link != null ? link.getRecommendedLiveIntervalMs() : LIVE_BASE_MS;
    }

    public boolean isStopped() {
        return stopped || link == null || link.isClosed();
    }

    // ====== DeliveryControllerPort ======
    @Override public DeliveryState getState() { return state; }

    /** Retourne le lien protocole sous-jacent (LcpLink ou Lc3Link).
     *  Permet à RegisterTabFragment d'appeler les méthodes polymorphiques
     *  comme getLeakAlertMessage() et isValveControlledByRegister(). */
    public com.pa.lcr.lcp.LcpLink getLink() { return link; }

    /** Net courant en litres depuis le dernier tick — -1.0 si aucun tick disponible */
    public double getLastNet() {
        LastTick t = lastTick;
        return (t != null) ? t.net : -1.0;
    }
    /** Gross courant en litres depuis le dernier tick */
    public double getLastGross() {
        LastTick t = lastTick;
        return (t != null) ? t.gross : -1.0;
    }

    /**
     * Lit net/gross depuis le hardware via withLcpLock — compatible avec le protocole LCP.
     * Utilise cachedDigits existant sans appeler ensureDigits().
     * @return double[]{net, gross} en litres, ou {-1,-1} si erreur
     */
    /** Dernière réponse réussie du registre au cycle net/gross (lecture #44/#45). lastTick ne bouge pas quand les valeurs sont stables (pause). */
    private volatile long lastCycleOkMs = 0L;
    /** Dernière lecture net/gross RÉUSSIE du tick rapide — le superviseur ne doit jamais conclure à partir d'un cache plus vieux. */
    private volatile long lastFastReadOkMs = 0L;
    private static final long SUPERVISION_DONNEES_MAX_AGE_MS = 4000L;
    public double[] readNetGrossFromHardware() {
        try {
            int digits = (cachedDigits >= 0) ? cachedDigits : 1;
            double scale = Math.pow(10, digits);
            int g = beI32(withLcpLock(() -> link.opGetField(FIELD_GROSS_COUNT)));
            int n = beI32(lcpGetField(FIELD_NET_COUNT));
            double netL   = n / scale;
            double grossL = g / scale;
            lastCycleOkMs = System.currentTimeMillis();   // ✅ 12 nov 2026 — le registre a répondu au cycle net/gross
            return new double[]{netL, grossL};
        } catch (Exception e) {
            return new double[]{-1.0, -1.0};
        }
    }
    @Override public boolean isPaused() { return state == DeliveryState.RUNNING_PAUSED; }

    @Override
    public boolean isDeliveryActive() {
        return state == DeliveryState.RUNNING_FLOWING || state == DeliveryState.RUNNING_PAUSED;
    }

    @Override public boolean isFlowOffStable() { return flowOffStable; }

    @Override
    public long getFlowOffAgeMs() {
        if (!sawFlowOnOnce) return 0L;
        if (flowOffStartMs <= 0L) return 0L;
        long now = System.currentTimeMillis();
        return Math.max(0L, now - flowOffStartMs);
    }

    // ✅ v7: exposer le nombre de décimales (#39) pour le formatage UI
    public int getDisplayDigits() {
        return (cachedDigits >= 0 ? cachedDigits : 3);
    }


    // ====== Logging ======
    @Override
    public void setLogTimestampsEnabled(boolean enabled) {
        if (isStopped()) return;
        try { io.execute(() -> logTsEnabled = enabled); }
        catch (java.util.concurrent.RejectedExecutionException ignored) {}
    }

    private String ioTs() {
        return IO_DF.get().format(new Date(System.currentTimeMillis()));
    }

    private void emitLog(String line) {
        Listener l = this.listener;
        if (l == null) return;
        if (logTsEnabled) {
            if (line != null && line.startsWith("[IO ")) l.onLog(line);
            else l.onLog("[IO " + ioTs() + "] " + line);
        } else {
            l.onLog(line);
        }
    }

    private static String stripIoPrefix(String s) {
        if (s == null) return "";
        if (!s.startsWith("[IO ")) return s;
        int idx = s.indexOf("] ");
        if (idx > 0 && idx + 2 <= s.length()) return s.substring(idx + 2);
        return s;
    }

    private static String msToUtcIso(long ms) {
        SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT);
        df.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return df.format(new Date(ms));
    }

    private static boolean isTxRxLine(String raw) {
        return raw.startsWith("TX:") || raw.startsWith("RX:") || raw.startsWith("↳");
    }

    @Override
    public void setListener(Listener listener) {
        this.listener = listener;
        if (listener == null) {
            link.setTraceSink(null);
            return;
        }
        link.setTraceSink(line -> {
            String raw = stripIoPrefix(line);
            if (!txRxEnabled && isTxRxLine(raw)) return;
            if (!liveSampleTraceEnabled && Boolean.TRUE.equals(inLiveSample.get()) && isTxRxLine(raw)) return;
            emitLog(line);
        });
    }

    @Override
    public void setTxRxLoggingEnabled(boolean enabled) {
        if (isStopped()) return;
        try {
            io.execute(() -> {
                if (isStopped()) return;
                txRxEnabled = enabled;
                // ✅ AJOUTÉ (13 août 2026) — même bouton "Afficher TX/RX" active
                // maintenant aussi les trames du tick live, plutôt que d'exiger
                // un deuxième interrupteur séparé pour ce diagnostic.
                liveSampleTraceEnabled = enabled;
                emitLog("[LOG] TX/RX " + (enabled ? "ON" : "OFF"));
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // Controller stale (executor déjà fermé) — ignorer silencieusement
        }
    }

    // =========================
    // Connected / init / shutdown
    // =========================
    @Override
    public void initialize() {
        io.execute(() -> {
            if (isStopped()) return;
            setState(DeliveryState.CONNECTED);
 // Auto close delivery for END path
 // ✅ (4 août 2026, demande Paul) — instrumenté : si ça échoue silencieusement,
 // le déclenchement auto du backup/push (fix 3 août) ne se lance jamais —
 // exactement la classe de bug du ticket 10909 (échec total, aucune trace).
 try { onDeliveryFinishedIfNeeded("END"); }
 catch (Exception e) {
     com.pa.lcr.lcp.log.LogBus.err(
         (link != null) ? (link.getHostAddr() & 0xFF) : -1,
         "DeliveryController.initialize", e);
 }

            emitLog("LCP pret (sans refresh automatique)");
            if (listener != null) listener.onLiveStatus("LIVE: CONNECTED - (pret)");

            // ✅ Sync date/heure tablette → registre à chaque connexion
            // ✅ FIX CRITIQUE (11 août 2026, demande Paul — trouvé en
            // traçant précisément l'horodatage d'un verrou LCP bloqué : le
            // début du blocage correspondait à 4ms près à la fin de CET
            // appel) — opSyncDateTime() était le SEUL appel LCP de toute
            // cette classe à contourner withLcpLock() — tous les autres
            // (opGetField, opGetMachineStatus, etc.) passent par le verrou
            // partagé, mais celui-ci accédait au transport directement.
            // Résultat : rien n'empêchait cet appel d'entrer en collision
            // avec un autre appel verrouillé (ex. le sondage périodique)
            // sur le MÊME transport physique — le verrou protège seulement
            // contre d'autres appelants verrouillés, pas contre un
            // appelant qui le contourne complètement. Corrigé pour utiliser
            // le même verrou que tout le reste.
            try {
                if (link instanceof com.pa.lcr.lcp.LcpLink) {
                    withLcpLockVoid(() -> { ((com.pa.lcr.lcp.LcpLink) link).opSyncDateTime(); return null; });
                    emitLog("[DATETIME] Sync date/heure OK");
                }
            } catch (Exception e) {
                emitLog("[DATETIME] Sync date/heure ERR: " + e.getMessage());
            }

// ✅ REPRO: APP_START best-effort (sans TX/RX)
try {
    JSONObject d = new JSONObject();
    safeJsonPut(d, "state", state.name());
    safeJsonPut(d, "media", resolveActiveMedia());
    safeJsonPut(d, "transport_key", (link != null) ? link.getTransportKey() : JSONObject.NULL);
    safeJsonPut(d, "to", (link != null) ? (link.getToAddr() & 0xFF) : -1);
    safeJsonPut(d, "from", (link != null) ? (link.getHostAddr() & 0xFF) : -1);
    reproEvent(DeliveryLogStore.LEVEL_INFO, "APP_START", "Controller initialize", d);
} catch (Exception ignored) {}

        });
    }

    @Override public void shutdown() { shutdown(true); }

    @Override
    public void shutdown(boolean closeTransport) {
        stopped = true;

        // ✅ Arrêter la boucle live tick
        try {
            if (liveTickFuture != null) { liveTickFuture.cancel(false); liveTickFuture = null; }
            if (supervisionFuture != null) { supervisionFuture.cancel(false); supervisionFuture = null; }
            if (pauseTickFuture != null) { pauseTickFuture.cancel(false); pauseTickFuture = null; }
            liveTickScheduler.shutdownNow();
            // ✅ AJOUTÉ (26 août 2026) — arrête aussi le nouvel exécuteur
            // séparé du superviseur, pour éviter une fuite de thread.
            supervisionScheduler.shutdownNow();
            // ✅ AJOUTÉ (23 sept 2026) — même chose pour l'exécuteur dédié
            // à RUNNING_PAUSED.
            pauseTickScheduler.shutdownNow();
        } catch (Exception ignored) {}

// ✅ REPRO: close session best-effort
try { reproStopBestEffort(closeTransport ? "shutdown/closeTransport" : "shutdown/logicOnly"); }
catch (Exception ignored) {}

        try { link.setTraceSink(null); } catch (Exception ignored) {}
        try { io.shutdownNow(); } catch (Exception ignored) {}
        setState(DeliveryState.DISCONNECTED);

        if (listener != null) {
            listener.onLiveStatus("LIVE: DISCONNECTED");
            listener.onLog(closeTransport ? "[LINK] Controller stopped / transport closed"
                    : "[LINK] Controller stopped (logic only)");
        }

        if (closeTransport) {
            try { link.close(); } catch (Exception ignored) {}
        } else {
            try { link.softClose(); } catch (Exception ignored) {}
        }
    }

    // ✅ FIX (6 août 2026, demande Paul — "lire comme humain les logs...
    // comprendre l'état réel du registre") — synthétise une phrase claire
    // décrivant l'état RÉEL du registre à ce moment précis, en reprenant le
    // ticket en cours et les dernières quantités connues (net/gross) — pas
    // juste le nom brut de l'enum d'état.
    private String describeStateHuman(DeliveryState s) {
        String ticket = (lastNumeroLivraison != null && !lastNumeroLivraison.isEmpty())
                ? ("ticket=" + lastNumeroLivraison) : "aucun ticket en cours";
        LastTick t = lastTick;
        String qty = (t != null) ? String.format(java.util.Locale.ROOT, "net=%.1fL gross=%.1fL", t.net, t.gross) : "";

        switch (s) {
            case DISCONNECTED:
                return "DÉCONNECTÉ — aucune communication avec le registre en ce moment";
            case CONNECTED:
                return "CONNECTÉ, prêt — aucune livraison en cours (" + ticket + ")";
            case PRESTART:
                return "DÉMARRAGE — préparation de la livraison en cours (" + ticket + ")";
            case RUNNING_FLOWING:
                return "EN LIVRAISON, flux actif — " + ticket + (qty.isEmpty() ? "" : (", " + qty));
            case RUNNING_PAUSED:
                return "EN LIVRAISON, EN PAUSE (pas de flux en ce moment) — " + ticket + (qty.isEmpty() ? "" : (", " + qty));
            case ENDING:
                return "FIN DE LIVRAISON en cours — " + ticket + (qty.isEmpty() ? "" : (", " + qty));
            default:
                return s.name() + " — " + ticket;
        }
    }

    private void setState(DeliveryState s) {
        // ✅ FIX CRITIQUE (12 août 2026, demande Paul — "je n'ai pas de
        // changement dans le tab") — trouvé : le retour anticipé
        // "if (state == s) return;" ci-dessous piégeait aussi la
        // planification du tick live (200ms) à l'intérieur du même bloc.
        // Si l'état était DÉJÀ RUNNING_FLOWING (via un autre chemin
        // atteignant la même conclusion avant), le VRAI setState(RUNNING_
        // FLOWING) — celui d'api_deliveryContinue(), après le vrai CMD_RUN
        // — devenait un no-op silencieux, et le tick rapide n'était JAMAIS
        // planifié. Résultat confirmé dans les logs : seul le cycle lent
        // de statut (~4-5s) tournait, jamais le vrai tick 200ms — d'où
        // "pas de changement visible dans le tab" pendant tout l'écoulement.
        // Corrigé : la planification du tick se fait maintenant AVANT le
        // retour anticipé, indépendamment de si state change vraiment —
        // ne replanifie que si le tick n'est pas déjà actif, donc aucun
        // risque de double-planification, mais ne dépend plus jamais de
        // "state == s" pour décider si le tick doit démarrer.
        if (s == DeliveryState.RUNNING_FLOWING) {
            // ✅ FIX CRITIQUE (12 août 2026, demande Paul — "il faut que ça
            // marche, tout le tab est lent") — trouvé le vrai dernier
            // morceau : liveNextAllowedMs est une variable UNIQUE, PARTAGÉE
            // entre le keep-alive lent (délai croissant 5s->60s pendant
            // l'inactivité) et le vrai tick rapide (200ms). Même avec le
            // tick correctement planifié toutes les 200ms (correctif
            // précédent), CHAQUE exécution vérifie cette même limite — si
            // le keep-alive avait grandi à 20-40s pendant l'attente avant
            // l'écoulement, le tick rapide restait bloqué par cette
            // ANCIENNE limite jusqu'à son expiration naturelle, malgré
            // d'être bien planifié. Confirmé : délai de ~15s observé entre
            // RUN envoyé et le vrai démarrage du tick rapide, correspondant
            // exactement à un reste de backoff lent. Corrigé : remise à
            // zéro explicite ICI, au vrai moment d'entrée en écoulement —
            // le tick rapide peut agir dès son tout premier appel.
            liveNextAllowedMs = 0L;
            ensureLiveTickSchedulerAlive();
            if (liveTickFuture == null || liveTickFuture.isDone()) {
                liveTickFuture = liveTickScheduler.scheduleWithFixedDelay(
                    () -> {
                        try {
                            if (!isStopped()) requestLiveSampleFast();
                        } catch (Exception ignored) {}
                    },
                    0, liveTickIntervalMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
            // ✅ AJOUTÉ (13 août 2026, demande Paul — "une supervision
            // automatique dans tous les cas quand on est en running_flowing")
            // — jusqu'ici, la logique flow-off-confirmé/preset-atteint dans
            // requestLiveSample() ne tournait que sur clic UI ou via
            // DeepLinkHandler.pollJobUntilDone(). Une livraison démarrée
            // directement par les boutons du tab (api_deliveryStartC, sans
            // lien profond) n'avait donc AUCUNE supervision automatique —
            // confirmé sur le terrain le 13 août : flow arrêté, personne
            // pour le détecter, opérateur obligé de forcer un STATUS_B pour
            // sortir. Ce scheduler tourne maintenant systématiquement dès
            // l'entrée en RUNNING_FLOWING, peu importe qui l'a démarrée.
            if (SUPERVISION_ENABLED && (supervisionFuture == null || supervisionFuture.isDone())) {
                ensureSupervisionSchedulerAlive();
                supervisionFuture = supervisionScheduler.scheduleWithFixedDelay(
                    () -> {
                        try {
                            if (isStopped()) return;
                            // ✅ FIX (13 août 2026, demande Paul — "ce n'est pas
                            // propre... le scan a été bloqué, le running flowing
                            // aussi") — trouvé : ce superviseur faisait doublon
                            // avec DeepLinkHandler.pollJobUntilDone(), qui sonde
                            // déjà le statut à cadence similaire pour toute
                            // livraison démarrée via deep link. Deux pollers
                            // indépendants tapant le même registre = exactement
                            // le problème déjà réglé le 7/12 août pour NodeScheduler
                            // (voir RegisterSessionManager.tick()), réintroduit ici
                            // par un chemin différent. Corrigé : si job.
                            // nextAllowedReadMs a été posé récemment (signe qu'un
                            // poller externe — api_deliveryJobGet()/pollJobUntilDone
                            // — vient de lire le statut), on se retire ce tour-ci.
                            // Ne s'active donc que pour les livraisons SANS poller
                            // externe (boutons locaux du tab, sans deep link) —
                            // exactement le trou qu'on voulait combler, sans dupliquer
                            // le travail déjà fait ailleurs.
                            // ✅ FIX (13 août 2026, demande Paul — "le scan
                            // product aussi a lagué, scope plus large") —
                            // trouvé : ce superviseur ne respectait pas
                            // scanInProgress, contrairement au keep-alive de
                            // NodeScheduler (RegisterSessionManager.tick(),
                            // ligne ~1169) qui saute son tour pour la même
                            // raison. Un scan matériel (16 slots × SET_FIELD/
                            // GET_FIELD, chacun via le même verrou partagé)
                            // qui tombe pendant que ce superviseur tourne
                            // aurait ajouté un troisième contendant sur le
                            // même verrou — même catégorie de problème que
                            // le doublon avec pollJobUntilDone, réglé juste
                            // au-dessus. Même garde ici, par cohérence.
                            if (scanInProgress) return;
                            // ✅ AJOUTÉ (27 août 2026, demande Paul —
                            // "continue à chercher") — même bug que
                            // scanInProgress : printInProgress était posé
                            // pendant REIMPRIMER/CUSTOM_PRINT mais jamais
                            // vérifié nulle part. Même garde ici.
                            if (printInProgress) return;
                            // ✅ RETIRÉ (13 août 2026, demande Paul — "les
                            // ticks sont super mais ils ne s'arrêtent plus
                            // car il ne valide plus si le flow est en
                            // transition off confirmation") — le garde
                            // anti-doublon ci-dessous (basé sur
                            // job.nextAllowedReadMs) sautait l'appel à
                            // requestLiveSample() AU COMPLET dès qu'un poller
                            // externe (pollJobUntilDone) était actif — ce qui
                            // est le cas pour QUASIMENT TOUTE livraison
                            // démarrée par deep link. Résultat : la logique
                            // de validation flow-off/RUNNING_PAUSED/auto-
                            // terminaison (qui vit UNIQUEMENT dans
                            // requestLiveSample(), pas dans le tick rapide
                            // ni dans api_deliveryJobGet()) ne s'exécutait
                            // plus jamais pour ces livraisons-là — le tick
                            // continuait de tourner indéfiniment sans que
                            // rien ne détecte l'arrêt du flow. La
                            // correction du doublon d'I/O ne doit jamais
                            // supprimer la validation elle-même — retiré.
                            // L'overlap d'I/O avec pollJobUntilDone reste
                            // possible mais son coût est maintenant borné
                            // par le timeout adaptatif STATUS (~3-4s max au
                            // lieu de 6-8s) — la correction prime sur la
                            // contention.
                            requestLiveSample();
                        } catch (Exception ignored) {}
                    },
                    SUPERVISION_INTERVAL_MS, SUPERVISION_INTERVAL_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        }

        // ✅ AJOUTÉ (23 sept 2026, demande Paul — validation dédiée
        // pendant RUNNING_PAUSED, même fréquence que le live tick, pour
        // détecter une reprise réelle sans clic Continuer). Même
        // principe que le bloc RUNNING_FLOWING ci-dessus : placé AVANT
        // le retour anticipé "state == s", pour ne jamais dépendre de
        // ça pour décider si cette boucle doit démarrer (même leçon que
        // le 12 août pour liveTickFuture).
        if (s == DeliveryState.RUNNING_PAUSED) {
            ensurePauseTickSchedulerAlive();
            if (pauseTickFuture == null || pauseTickFuture.isDone()) {
                pauseTickBaselineNet = -1; // capturé au premier tick, voir ci-dessous
                pauseTickFuture = pauseTickScheduler.scheduleWithFixedDelay(
                    () -> {
                        try {
                            if (isStopped() || state != DeliveryState.RUNNING_PAUSED) return;
                            double[] ng = readNetGrossFromHardware();
                            if (ng == null || ng.length < 2) return;
                            double netActuel = ng[0]; // {netL, grossL} — confirmé dans readNetGrossFromHardware()
                            if (netActuel < 0) return; // -1.0 = échec de lecture (sentinelle), jamais une vraie base
                            if (pauseTickBaselineNet < 0) {
                                pauseTickBaselineNet = netActuel;
                                return; // première lecture — juste établir la base
                            }
                            if (netActuel <= pauseTickBaselineNet) return; // rien n'a bougé
                            int[] ds = lcpDeliveryStatus();
                            boolean flowActiveMaintenant = (ds[1] & DC_FLOW_ACTIVE) != 0;
                            if (!flowActiveMaintenant) return;
                            // ✅ net/gross a réellement augmenté ET le registre
                            // confirme flowActive — reprise réelle, confirmée
                            // par deux sources indépendantes, pas une seule.
                            // ✅ CORRIGÉ (23 sept 2026, demande Paul — "je
                            // veux un log tab et support quand cela
                            // arrive") — trouvé : emitLog() n'appelle que
                            // listener.onLog(), qui ne fait QUE
                            // scheduleLogRefresh() côté Fragment, jamais
                            // LogBus.api() — invisible dans Support ET
                            // dans l'onglet log. Remplacé par LogBus.api()
                            // directement, même mécanisme déjà utilisé
                            // ailleurs dans ce fichier (PAUSE-REASON,
                            // DEV-STATUS-CHANGE), confirmé visible aux
                            // deux endroits.
                            try {
                                // ✅ CORRIGÉ (build CI) — job n'est pas un
                                // champ accessible depuis setState() (il
                                // l'était dans la fonction où ce patron a
                                // été copié) — retiré, non essentiel ici.
                                com.pa.lcr.lcp.log.LogBus.api(resolveLcpNode(),
                                    "[REPRISE-AUTO] net augmenté (" + pauseTickBaselineNet + "→" + netActuel
                                    + "L) et flowActive confirmé pendant RUNNING_PAUSED sans clic Continuer");
                            } catch (Exception ignoredTraceReprise) {}
                            if (listener != null) {
                                listener.onLiveStatus("LIVE: RUNNING_FLOWING (FLOW ON)");
                            }
                            setState(DeliveryState.RUNNING_FLOWING);
                        } catch (Exception ignored) {}
                    },
                    0, liveTickIntervalMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        }

        if (state == s) return;
        DeliveryState prevState = state;
        state = s;

        // ✅ Arrêt du tick automatique — seulement en quittant RUNNING_FLOWING
        // (le démarrage se fait maintenant plus haut, avant le retour anticipé).
        if (s != DeliveryState.RUNNING_FLOWING) {
            if (liveTickFuture != null) {
                liveTickFuture.cancel(false);
                liveTickFuture = null;
            }
            // ✅ AJOUTÉ (13 août 2026) — arrêt symétrique du superviseur.
            // Redémarre automatiquement si l'écoulement reprend (RUNNING_
            // FLOWING revisité), même logique que le tick live ci-dessus.
            if (supervisionFuture != null) {
                supervisionFuture.cancel(false);
                supervisionFuture = null;
            }
        }
        // ✅ AJOUTÉ (23 sept 2026, demande Paul) — arrêt symétrique de la
        // boucle dédiée à RUNNING_PAUSED, dès qu'on la quitte (retour au
        // flux, ou fin de livraison) — jamais active en même temps que
        // liveTickFuture, par construction.
        if (s != DeliveryState.RUNNING_PAUSED && pauseTickFuture != null) {
            pauseTickFuture.cancel(false);
            pauseTickFuture = null;
        }
 // Auto close delivery on end-of-delivery transitions
 if ((prevState == DeliveryState.RUNNING_FLOWING || prevState == DeliveryState.RUNNING_PAUSED)
         && s == DeliveryState.CONNECTED) {
     onDeliveryFinishedIfNeeded("FSM");
 }


        if (listener != null) listener.onStateChanged(s);

        // ✅ FIX (6 août 2026, demande Paul — "je veux qu'on puisse lire
        // comme humain les logs et comprendre l'état réel du registre... on
        // a plusieurs lignes qui ne donnent aucune explication") — au lieu
        // de laisser "STATE=RUNNING_FLOWING" seul, sans contexte, une phrase
        // synthétisée accompagne maintenant chaque changement d'état,
        // reprenant le ticket et les dernières quantités connues.
        try {
            emitLog("[ÉTAT] " + describeStateHuman(s));
        } catch (Exception ignored) {}

// ✅ REPRO: transition FSM (sans TX/RX)
try {
    JSONObject d = new JSONObject();
    safeJsonPut(d, "from", (prevState != null) ? prevState.name() : "null");
    safeJsonPut(d, "to", (s != null) ? s.name() : "null");
    safeJsonPut(d, "media", resolveActiveMedia());
    safeJsonPut(d, "transport_key", (link != null) ? link.getTransportKey() : JSONObject.NULL);
    safeJsonPut(d, "to", (link != null) ? (link.getToAddr() & 0xFF) : -1);
    safeJsonPut(d, "from_addr", (link != null) ? (link.getHostAddr() & 0xFF) : -1);
    reproEvent(DeliveryLogStore.LEVEL_INFO, "FSM_STATE_CHANGED", "State transition", d);
} catch (Exception ignored) {}


        // ✅ TickBus: publier le changement d'état immédiatement
        try {
            LastTick prev = lastTick;
            double net = (prev != null) ? prev.net : 0.0;
            double gross = (prev != null) ? prev.gross : 0.0;
            int dev = (prev != null) ? prev.devStatus : (lastDevStatusKnown >= 0 ? lastDevStatusKnown : -1);
            int prn = (prev != null) ? prev.prnStatus : (lastPrnStatusKnown >= 0 ? lastPrnStatusKnown : -1);
            int ds = (prev != null) ? prev.delStatus : 0;
            int dc = (prev != null) ? prev.delCode : 0;
            publishTickIfChanged(net, gross, dev, prn, ds, dc, s);
        } catch (Exception ignored) {}
    }

    // =========================
    // A / B / C (UI)
    // =========================
    @Override public void refreshProducts() { emitLog("refreshProducts ignore"); }

    @Override
    public void selectProduct(int product1to16) {
        io.execute(() -> {
            if (isStopped()) return;
            try {
                int idx0 = product1to16 - 1;
                lcpSetField(FIELD_ACTIVE_PRODUCT, new byte[]{(byte) idx0});
            } catch (Exception e) {
                handleIoFailure("selectProduct", e);
            }
        });
    }

    @Override
    public void requestStatus() {
        requestStatusInternal(true);
    }

    // ✅ FIX (6 août 2026, demande Paul — "pourquoi j'ai UI_STATUS_B plusieurs
    // fois... même timestamp REPRO à chaque fois") — trouvé : mon propre
    // fix du 5 août (ping léger périodique pendant CONNECTED, pour éviter
    // qu'un port USB reste silencieux trop longtemps — voir NodeScheduler)
    // appelait requestStatus() directement, qui logue TOUJOURS "UI_STATUS_B
    // — Status requested" — comme si c'était un vrai clic manuel sur le
    // bouton Status, peu importe la vraie source. Le keep-alive automatique
    // toutes les 5s se faisait donc passer pour une action utilisateur
    // répétée. Séparé : le keep-alive appelle maintenant une variante
    // interne SANS le repro event trompeur — même requête matérielle, mais
    // étiquetée honnêtement.
    void requestStatusKeepAlive() {
        requestStatusInternal(false);
    }

    private void requestStatusInternal(boolean isManualUiAction) {
        io.execute(() -> {
            if (isStopped()) return;
            try {
                
// ✅ REPRO: intent Status (B) — seulement si déclenché par une vraie
// action UI (bouton Status), jamais pour le keep-alive automatique.
if (isManualUiAction) {
try {
    JSONObject d0 = new JSONObject();
    safeJsonPut(d0, "media", resolveActiveMedia());
    safeJsonPut(d0, "state", state.name());
    safeJsonPut(d0, "transport_key", (link != null) ? link.getTransportKey() : JSONObject.NULL);
    reproEvent(DeliveryLogStore.LEVEL_INFO, "UI_STATUS_B", "Status requested", d0);
} catch (Exception ignored) {}
}

FullStatus fs = readFullStatus("status/full");

                // ✅ Delivery Status bit 0x0040 : "delivery terminated due to too many
                // pulser reversals" (retour d'air) — signal OFFICIEL du protocole LCR-II,
                // détecté ici en priorité (avant tout simple test de signe négatif).
                // Correction automatique : diagnosticReset (valide/confirme le retour
                // net/gross) → CMD_RUN (reprise à 0), puis notification pour
                // persistance/sync Dataverse. Pas de CMD_END — le registre a déjà
                // terminé la livraison lui-même ("was terminated"), donc CMD_END
                // risquerait d'imprimer un ticket dupliqué inutile.
                // ✅ Délégué à link.isPulserReversalTerminated() — DeliveryController
                // reste générique. Sur LCR-II (LcpLink), c'est le bit 0x0040. Un futur
                // Lc3Link pourra redéfinir sa propre logique (ou toujours retourner
                // false si le concept n'existe pas sur ce type de registre) sans
                // jamais toucher à ce fichier.
                if (link.isPulserReversalTerminated(fs.delStatus)) {
                    checkPulserReversalAndCorrect();
                }


                // keep last known dev/prn for B+ tick bus
                final int prevDevStatusKnown = lastDevStatusKnown;
                lastDevStatusKnown = fs.devStatus;
                lastPrnStatusKnown = fs.prnStatus;

                // ✅ FIX (4 août 2026, demande Paul) — décodé maintenant via
                // LcpLink.decodeDeviceStatus() (doc protocole officielle,
                // page 59 "Machine Code Bits") au lieu de rester un octet brut
                // opaque. Ce qui semblait une fluctuation suspecte
                // (0x21→0x01→0x61) est en réalité un comportement NORMAL :
                // switch=RUN à chaque fois, seul l'état machine change
                // légitimement (END_DELIVERY → RUN → WAIT_NO_FLOW) au fil
                // d'une vraie livraison.
                LcpLink.DeviceStatusDecoded devDecoded = LcpLink.decodeDeviceStatus(fs.devStatus);
                // ✅ FIX (6 août 2026, demande Paul — "je garderais le hex
                // aussi en dessous... plus tard ce sera du VT100, Modbus TCP
                // ou autre, mais on aura le même comportement, d'une source
                // différente") — le texte lisible s'AJOUTE au hex brut, ne le
                // remplace plus. Peu importe la source protocole (LCR-II ici,
                // LC3/Modbus/VT100 plus tard), le hex brut original reste
                // toujours visible pour vérification/comparaison, avec la
                // traduction humaine juste au-dessus.
                // ✅ FIX CRITIQUE (11 août 2026, demande Paul — "si l'option
                // est 0 ou 1 on revient avec le normal, on doit bloquer; si
                // on est sur l'option 2 on passe par-dessus, pas de garbage
                // dans le tab") — comportement maintenant conditionnel sur
                // TicketRequired (#37), pas juste "est-ce que ça a changé" :
                // - TicketRequired 0/1 : comportement NORMAL, complet —
                //   prnStatus/delStatus comptent pleinement, une erreur
                //   d'imprimante DOIT rester visible (elle bloque vraiment
                //   une livraison dans ce cas, per la doc officielle).
                // - TicketRequired 2 : prnStatus et le bit "fin de livraison
                //   demandée" (delStatus 0x0400) sont exclus de la
                //   comparaison — l'impression étant désactivée par
                //   conception, ce bruit n'a plus aucune valeur informative
                //   et ne doit plus jamais réapparaître dans le tab.
                boolean printDisabled = isTicketRequiredNeverPrint();
                boolean statusChanged;
                if (printDisabled) {
                    int dsFiltered = fs.delStatus & ~0x0400; // masque le bit "fin de livraison demandée"
                    int dsLastFiltered = lastLoggedStatusDs & ~0x0400;
                    statusChanged = (fs.devStatus != lastLoggedStatusDev)
                            || (dsFiltered != dsLastFiltered)
                            || (fs.delCode != lastLoggedStatusDc);
                    // prnStatus volontairement exclu de la comparaison ici
                } else {
                    statusChanged = (fs.devStatus != lastLoggedStatusDev)
                            || (fs.prnStatus != lastLoggedStatusPrn)
                            || (fs.delStatus != lastLoggedStatusDs)
                            || (fs.delCode != lastLoggedStatusDc);
                }
                if (statusChanged) {
                    emitLog(String.format("[STATUS] %s | %s | %s",
                            devDecoded, LcpLink.describeDelCode(fs.delCode), LcpLink.describeDelStatus(fs.delStatus)));
                    emitLog(String.format("[STATUS-HEX] dev=0x%02X prn=0x%02X ds=0x%04X dc=0x%04X",
                            fs.devStatus, fs.prnStatus, fs.delStatus, fs.delCode));
                    lastLoggedStatusDev = fs.devStatus;
                    lastLoggedStatusPrn = fs.prnStatus;
                    lastLoggedStatusDs = fs.delStatus;
                    lastLoggedStatusDc = fs.delCode;
                }

                // ✅ (4 août 2026, demande Paul) — un changement de devStatus pendant
                // une fenêtre affichée comme stable (ex. RUNNING_FLOWING continu)
                // n'était visible qu'en comparant manuellement des lignes [STATUS]
                // une par une dans le log brut — rien ne le signalait comme
                // événement distinct dans Support/LogBus. Élevé ici en événement
                // explicite dès que la valeur change, avec le décodage lisible —
                // un changement d'état machine légitime (ex. RUN→WAIT_NO_FLOW) se
                // distingue maintenant clairement d'une vraie anomalie.
                if (prevDevStatusKnown >= 0 && prevDevStatusKnown != fs.devStatus) {
                    LcpLink.DeviceStatusDecoded prevDecoded = LcpLink.decodeDeviceStatus(prevDevStatusKnown);
                    // ✅ CORRIGÉ (23 sept 2026, demande Paul — "je me
                    // demande où tu le prends car c'est un seul
                    // registre") — link.getHostAddr() est l'adresse de
                    // l'HÔTE (la tablette) sur le bus LCP, pas le node
                    // du registre — confondait les deux, affichant un
                    // node fantôme (255/0xFF, jamais configuré) au lieu
                    // du vrai node. resolveLcpNode(), déjà utilisé
                    // ailleurs dans ce fichier (TICKET-SOURCE), donne le
                    // vrai node.
                    com.pa.lcr.lcp.log.LogBus.api(resolveLcpNode(),
                        String.format("[DEV-STATUS-CHANGE] %s → %s (état contrôleur=%s)",
                            prevDecoded, devDecoded, state != null ? state.name() : "?"));
                }

                ensureDigits();
                double scale = Math.pow(10, cachedDigits);

                int gRaw = beI32(lcpGetField(FIELD_GROSS_COUNT));
                int nRaw = beI32(lcpGetField(FIELD_NET_COUNT));

                double net = nRaw / scale;
                double gross = gRaw / scale;

                if (listener != null) listener.onLiveQty(net, gross);

                // ✅ TickBus: push on change (B+ includes dev/prn/ds/dc/state)
                publishTickIfChanged(net, gross, fs.devStatus, fs.prnStatus, fs.delStatus, fs.delCode, state);

                // ✅ Ticket info (UI): ticket_no (#23). delivery_uid est inconnu ici => null
                try {
 String tno = readTicketNo23();
 String uid = null;
 String n = lastNumeroLivraison;
 if (n != null && !n.trim().isEmpty() && tno != null && !tno.trim().isEmpty()) {
 uid = n.trim() + "-" + tno.trim();
 }
 if (listener != null) listener.onTicketInfo(tno, uid, isManualUiAction);
 // ✅ AJOUTÉ (4 sept 2026, demande Paul — "avant de passer à l'étape
 // 2, si on a une erreur là, le reste ne peut pas continuer, il
 // faut repasser en boucle") — confirmé, l'exception ici était déjà
 // attrapée et ignorée silencieusement, ne remontait jamais jusqu'à
 // registreOk (INIT 1/7), qui ne vérifiait que l'état de connexion,
 // jamais le vrai succès de cette lecture. Vrai drapeau exposé.
 dernierTicketReadReussi = true;
 } catch (Exception eTicket) {
 dernierTicketReadReussi = false;
 android.util.Log.w("DeliveryController", "requestStatus: readTicketNo23() ERR — " + eTicket.getMessage());
 }

            } catch (Exception e) {
                handleIoFailure("status", e);
            }
        });
    }

    @Override
    public void alignOrRecover() {
        io.execute(() -> {
            if (isStopped()) return;
            try {
                emitLog("[A] Align / recover requested");

// ✅ REPRO: action A
try {
    JSONObject d = new JSONObject();
    safeJsonPut(d, "media", resolveActiveMedia());
    safeJsonPut(d, "state", state.name());
    safeJsonPut(d, "transport_key", (link != null) ? link.getTransportKey() : JSONObject.NULL);
    reproEvent(DeliveryLogStore.LEVEL_INFO, "UI_A", "Align/recover requested", d);
} catch (Exception ignored) {}

                doAlignOrRecoverFull();
            } catch (Exception e) {
                handleIoFailure("alignOrRecover", e);
            }
        });
    }

    @Override
    public void startDelivery(int product1to16, double presetNet) {
        io.execute(() -> {
            if (isStopped()) return;
            if (state == DeliveryState.PRESTART || state == DeliveryState.ENDING) return;
            emitLog("[C] New delivery requested");

// ✅ REPRO: intent C (sans IO additionnel)
try {
    JSONObject d = new JSONObject();
    safeJsonPut(d, "media", resolveActiveMedia());
    safeJsonPut(d, "transport_key", (link != null) ? link.getTransportKey() : JSONObject.NULL);
    safeJsonPut(d, "state", state.name());
    safeJsonPut(d, "product", product1to16);
    safeJsonPut(d, "preset_net", presetNet);
    reproEvent(DeliveryLogStore.LEVEL_INFO, "UI_C", "New delivery requested", d);
} catch (Exception ignored) {}

            final long deadline = System.currentTimeMillis() + START_RETRY_WINDOW_MS;
            try {
                FullStatus fs = retryUntilDeadline(deadline, "C/full-precheck", () -> readFullStatus("C/full"));

// ✅ REPRO: décision C (precheck) sans changer la logique
try {
    JSONObject d = new JSONObject();
    safeJsonPut(d, "media", resolveActiveMedia());
    safeJsonPut(d, "transport_key", (link != null) ? link.getTransportKey() : JSONObject.NULL);
    safeJsonPut(d, "delStatus", fs.delStatus);
    safeJsonPut(d, "delCode", fs.delCode);
    safeJsonPut(d, "ticketPending", fs.ticketPending ? 1 : 0);
    safeJsonPut(d, "deliveryActive", fs.deliveryActive ? 1 : 0);
    safeJsonPut(d, "flowActive", fs.flowActive ? 1 : 0);
    safeJsonPut(d, "product", product1to16);
    safeJsonPut(d, "preset_net", presetNet);
    reproEvent(DeliveryLogStore.LEVEL_INFO, "UI_C_PRECHECK", "C precheck status", d);
} catch (Exception ignored) {}


                // keep last known dev/prn for B+ tick bus
                lastDevStatusKnown = fs.devStatus;
                lastPrnStatusKnown = fs.prnStatus;

                // TickBus publish on status check
                // (net/gross unknown here, keep prev values)
                try {
                    LastTick prev = lastTick;
                    double net = (prev != null) ? prev.net : 0.0;
                    double gross = (prev != null) ? prev.gross : 0.0;
                    publishTickIfChanged(net, gross, fs.devStatus, fs.prnStatus, fs.delStatus, fs.delCode, state);
                } catch (Exception ignored) {}

                if (fs.deliveryActive) {
                    setState(DeliveryState.CONNECTED);
                    if (listener != null) {
                        if (fs.ticketPending) listener.onLiveStatus("LIVE: CONNECTED - Ticket pending");
                        else listener.onLiveStatus("LIVE: CONNECTED - Delivery active (use A)");
                    }
                    return;
                }
                if (fs.ticketPending) {
                    setState(DeliveryState.CONNECTED);
                    if (listener != null) listener.onLiveStatus("LIVE: CONNECTED - Ticket pending");
                    return;
                }
                if (fs.flowActive) {
                    setState(DeliveryState.CONNECTED);
                    if (listener != null) listener.onLiveStatus("LIVE: CONNECTED - Flow active (use A)");
                    return;
                }
                doStartNewDeliveryWithRetry(deadline, product1to16, presetNet);
            } catch (Exception e) {
                handleIoFailure("startDelivery(C-intent)", e);
            }
        });
    }

    private void doStartNewDeliveryWithRetry(long deadlineMs, int product1to16, double presetNet) throws Exception {
        if (isStopped()) return;
        setState(DeliveryState.PRESTART);

        flowOffStable = false;
        sawFlowOnOnce = false;
        reprisePauseReads = 0; reprisePauseSinceMs = 0L;
        flowOffStartMs = 0L;
        lastCountsChangeMs = 0L;
        lastGrossRaw = -1;
        lastNetRaw = -1;
        // ✅ AJOUTÉ (28 août 2026) — évite qu'un compteur laissé à 1 par
        // une livraison précédente (glitch isolé, jamais confirmé) fasse
        // basculer prématurément la nouvelle livraison dès son 2e cycle.
        consecutiveInactiveReads = 0;
        // ✅ AJOUTÉ (28 août 2026) — force une vraie lecture delStatus/
        // delCode dès le tout premier cycle rapide de cette livraison.
        fastTickCycleCount = 0;
        // ✅ AJOUTÉ (28 août 2026, demande Paul — "je vois vraiment
        // running_flowing, ensuite connected ready ensuite running_flowing"
        // — trouvé en traçant le vrai logcat : à 14:54:00.214, ~2s après
        // ARMED, le log "[ÉTAT] EN LIVRAISON, flux actif" affichait déjà
        // net=9.9L gross=10.1L — exactement les valeurs FINALES de la
        // livraison PRÉCÉDENTE, alors que celle-ci venait tout juste de
        // démarrer. Cause : lastTick n'était JAMAIS remis à zéro entre
        // deux livraisons — describeStateHuman() (et tout autre lecteur de
        // lastTick) continuait d'afficher les anciennes valeurs jusqu'à ce
        // que le tick rapide de la NOUVELLE livraison fasse sa première
        // vraie lecture — une fenêtre qui peut prendre plusieurs secondes
        // sous contention (confirmé dans ce même log : ~2.7s d'attente de
        // verrou juste après l'armement). Pendant cette fenêtre, l'écran
        // pouvait montrer des données incohérentes avec le vrai état
        // (flux réellement à 0, mais net/gross affichant l'ancienne
        // livraison) — assez pour ressembler à un flottement d'état vu de
        // l'écran, même si le state machine lui-même restait correct.
        lastTick = null;
        // ✅ AJOUTÉ (28 août 2026, demande Paul — "je vois le registre se
        // rendre à 0.0... mais je ne le vois pas dans la section live") —
        // même classe de bug que lastTick ci-dessus : lastHeartbeatMs
        // n'était jamais remis à zéro entre deux livraisons. Le premier
        // heartbeat (qui pousse "LIVE: RUNNING_FLOWING..." à l'écran) est
        // gardé par "maintenant - lastHeartbeatMs >= 2000ms" — si la
        // livraison PRÉCÉDENTE avait un heartbeat récent, la nouvelle
        // livraison devait attendre jusqu'à 2s de plus (calculées depuis
        // l'ancien timestamp, pas depuis son propre démarrage) avant que
        // "Live" ne reflète enfin RUNNING_FLOWING — donnant l'impression
        // que l'état n'était jamais affiché du tout si on regardait tôt.
        lastHeartbeatMs = 0L;
        liveBackoffMs = LIVE_BASE_MS;
        liveNextAllowedMs = 0L;
        liveLastSkipLogMs = 0L;
        continueGraceUntilMs = 0L;

        retryUntilDeadline(deadlineMs, "SET_FIELD#0", () -> {
            int idx0 = product1to16 - 1;
            lcpSetField(FIELD_ACTIVE_PRODUCT, new byte[]{(byte) idx0});
            return null;
        });

        retryUntilDeadline(deadlineMs, "GET_FIELD#39", () -> { ensureDigits(); return null; });

        retryUntilDeadline(deadlineMs, "SET_FIELD#6", () -> { writePresetNet_WithCacheOrFallback(presetNet); return null; });

        retryUntilDeadline(deadlineMs, "RUN(0x00)", () -> { lcpIssueCommand(CMD_RUN);

// ✅ REPRO: RUN sent
try {
    JSONObject d = new JSONObject();
    safeJsonPut(d, "media", resolveActiveMedia());
    safeJsonPut(d, "transport_key", (link != null) ? link.getTransportKey() : JSONObject.NULL);
    safeJsonPut(d, "product", product1to16);
    safeJsonPut(d, "preset_net", presetNet);
    safeJsonPut(d, "digits", cachedDigits);
    reproEvent(DeliveryLogStore.LEVEL_INFO, "DELIVERY_RUN_SENT", "RUN sent", d);
} catch (Exception ignored) {}
 

 // === DELIVERY START (UI path) ===
 try {
     deliveryInProgress = true;
     deliveryStartMs = System.currentTimeMillis();
 } catch (Exception ignored) {}
return null; });

        setState(DeliveryState.RUNNING_PAUSED);
        if (listener != null) listener.onLiveStatus("LIVE: RUNNING_PAUSED (Flow OFF)");
    }

    // =========================
    // Continue / Finish (UI)
    // =========================
    @Override
    public void resumeIfPaused() {
        io.execute(() -> {
            if (isStopped()) return;
            try {
                if (state != DeliveryState.RUNNING_PAUSED) return;
                long now = System.currentTimeMillis();
                if ((now - lastContinueClickMs) < CONTINUE_DEBOUNCE_MS) return;
                lastContinueClickMs = now;
                if (continueGraceUntilMs > now) return;

                lcpIssueCommand(CMD_RUN);
                continueGraceUntilMs = now + CONTINUE_GRACE_MS;

// ✅ REPRO: continue
try {
    JSONObject d = new JSONObject();
    safeJsonPut(d, "media", resolveActiveMedia());
    safeJsonPut(d, "transport_key", (link != null) ? link.getTransportKey() : JSONObject.NULL);
    safeJsonPut(d, "state", state.name());
    safeJsonPut(d, "grace_until_ms", continueGraceUntilMs);
    reproEvent(DeliveryLogStore.LEVEL_INFO, "UI_CONTINUE", "Continue (RUN) requested", d);
} catch (Exception ignored) {}


                setState(DeliveryState.RUNNING_FLOWING);
                if (listener != null) listener.onLiveStatus("LIVE: RUNNING_FLOWING (Flow OFF - waiting progression)");

            } catch (Exception e) {
                continueGraceUntilMs = 0L;
                handleIoFailure("resumeIfPaused", e);
            }
        });
    }

    /**
     * Termine la livraison quel que soit l'état courant (RUNNING_FLOWING ou RUNNING_PAUSED).
     * Utilisé uniquement par le flux d'annulation opérateur.
     * N'affecte pas endDelivery() ni le flux normal.
     */
    public void forceEnd() {
        io.execute(() -> {
            if (isStopped()) return;
            try {
                emitLog("[CANCEL] forceEnd — CMD_END depuis état " + state.name());
                lcpIssueCommand(CMD_END);
            } catch (Exception e) {
                emitLog("[CANCEL] forceEnd ERR: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            }
        });
    }

    /**
     * Version SYNCHRONE de forceEnd() — bloque l'appelant jusqu'à confirmation
     * que le registre a quitté l'état de livraison (deliveryActive == false),
     * ou jusqu'au timeout. Utilisé par le flux d'annulation opérateur pour
     * éviter qu'un oneshot/start suivant tombe sur un état transitoire.
     * N'affecte pas forceEnd() (asynchrone) ni le flux normal.
     */
    public boolean forceEndSync(long timeoutMs) {
        if (isStopped()) return false;
        // ✅ AJOUTÉ (28 août 2026) — voir déclaration de
        // dernierArretEstAnnulation. forceEndSync() n'est appelée QUE par
        // le code d'annulation (tag [CANCEL] confirmé juste en dessous) —
        // légitime de poser ce drapeau ici, sans condition.
        dernierArretEstAnnulation = true;
        try {
            emitLog("[CANCEL] forceEndSync — CMD_END depuis état " + state.name());
            lcpIssueCommand(CMD_END);
        } catch (Exception e) {
            emitLog("[CANCEL] forceEndSync ERR: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            return false;
        }
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try { Thread.sleep(300); } catch (InterruptedException ignored) {}
            try {
                int[] ds = lcpDeliveryStatus();
                int delCode = ds[1];
                boolean deliveryActive = (delCode & DC_DELIVERY_ACTIVE) != 0;
                if (!deliveryActive) {
                    emitLog("[CANCEL] forceEndSync confirmed=true");
                    return true;
                }
            } catch (Exception ignored) {}
        }
        emitLog("[CANCEL] forceEndSync confirmed=false (timeout)");
        return false;
    }

    public void endDelivery() {
        io.execute(() -> {
            if (isStopped()) return;
            try {
                if (state != DeliveryState.RUNNING_PAUSED) return;
                if (!flowOffStable && !sawFlowOnOnce) return;

                

// ✅ REPRO: END requested
try {
    JSONObject d0 = new JSONObject();
    safeJsonPut(d0, "media", resolveActiveMedia());
    safeJsonPut(d0, "transport_key", (link != null) ? link.getTransportKey() : JSONObject.NULL);
    safeJsonPut(d0, "state", state.name());
    safeJsonPut(d0, "flowOffStable", flowOffStable ? 1 : 0);
    safeJsonPut(d0, "sawFlowOnOnce", sawFlowOnOnce ? 1 : 0);
    reproEvent(DeliveryLogStore.LEVEL_INFO, "UI_END", "End requested", d0);
} catch (Exception ignored) {}

setState(DeliveryState.ENDING);

                lcpIssueCommand(CMD_END);

// ✅ REPRO: END sent
try {
    JSONObject d1 = new JSONObject();
    safeJsonPut(d1, "media", resolveActiveMedia());
    safeJsonPut(d1, "transport_key", (link != null) ? link.getTransportKey() : JSONObject.NULL);
    reproEvent(DeliveryLogStore.LEVEL_INFO, "DELIVERY_END_SENT", "END sent", d1);
} catch (Exception ignored) {}


                long deadline = System.currentTimeMillis() + 15_000;
                while (!isStopped() && System.currentTimeMillis() < deadline) {
                    FullStatus fs = safeReadFullStatusNoThrow();
                    if (fs != null && !fs.deliveryActive && !fs.flowActive) break;
                    try { Thread.sleep(500); } catch (InterruptedException ignored) {}
                }

                FullStatus fsAfter = safeReadFullStatusNoThrow();
                if (fsAfter != null && fsAfter.ticketPending) clearTicketPendingLoop();

                setState(DeliveryState.CONNECTED);
                if (listener != null) listener.onLiveStatus("LIVE: CONNECTED - Ready");

// ✅ REPRO: end completed (ready)
try {
    JSONObject d2 = new JSONObject();
    safeJsonPut(d2, "media", resolveActiveMedia());
    safeJsonPut(d2, "transport_key", (link != null) ? link.getTransportKey() : JSONObject.NULL);
    safeJsonPut(d2, "state", state.name());
    if (fsAfter != null) {
        safeJsonPut(d2, "delStatus", fsAfter.delStatus);
        safeJsonPut(d2, "delCode", fsAfter.delCode);
        safeJsonPut(d2, "ticketPending", fsAfter.ticketPending ? 1 : 0);
    }
    reproEvent(DeliveryLogStore.LEVEL_INFO, "DELIVERY_END_DONE", "End done (ready)", d2);
} catch (Exception ignored) {}


            } catch (Exception e) {
                handleIoFailure("endDelivery", e);
            }
        });
    }

    // =========================
    // LIVE sample (UI logic)
    // =========================
    // ✅ Configurer l'intervalle live tick selon profil registre
    // Appeler depuis applyRegisterProfile: LCR-II → 200ms, LC3 → 800ms
    public void setLiveTickIntervalMs(long intervalMs) {
        liveTickIntervalMs = Math.max(100, intervalMs);
    }

    // ✅ Lecture rapide net/gross uniquement — pour le live tick pendant RUNNING_FLOWING
    // Évite GET_DELIVERY_STATUS + GET_MACHINE_STATUS à chaque tick
    private void requestLiveSampleFast() {
        io.execute(() -> {
            if (isStopped()) return;
            if (state != DeliveryState.RUNNING_FLOWING) return;
            // ✅ AJOUTÉ (27 août 2026, demande Paul — "je veux trouver
            // pourquoi j'ai un lag dans le running_flowing... regarde ce
            // que fait le code") — trouvé : le superviseur (ligne ~1348)
            // ET le keep-alive de NodeScheduler respectent déjà
            // scanInProgress — mais PAS le tick rapide ici, celui qui
            // donne les vraies valeurs en direct pendant RUNNING_FLOWING.
            // Confirmé par log réel : [SCAN-AUTO] démarrage à 624ms avant
            // RUNNING_FLOWING-DÉBUT, suivi immédiatement de "Queued
            // timeout last=0x26" — le tick rapide continuait de se battre
            // pour le même verrou LCP pendant tout le scan (16 lectures
            // séquentielles), sans jamais céder sa place. Même garde
            // ajoutée ici, par cohérence avec les deux autres.
            if (scanInProgress) return;
            // ✅ AJOUTÉ (27 août 2026, demande Paul — "continue à
            // chercher") — même bug, pour l'impression cette fois.
            // printInProgress (posé pendant REIMPRIMER/CUSTOM_PRINT,
            // confirmé dans le log : 15 lignes × ~100-200ms chacune,
            // plusieurs secondes de communication LCP réelle) n'était
            // jamais vérifié ici non plus.
            if (printInProgress) return;
            // ✅ FIX CRITIQUE (12 août 2026, demande Paul — "je t'ai dit que
            // je ne veux AUCUNE mémoire pendant le live") — retiré
            // complètement la vérification liveNextAllowedMs ici. Cette
            // variable appartient au mécanisme LENT (keep-alive à délai
            // croissant pendant l'inactivité) — elle n'a AUCUNE raison
            // d'exister dans le chemin rapide, puisque le PLANIFICATEUR
            // (liveTickScheduler, cadence fixe liveTickIntervalMs) contrôle
            // déjà le rythme à lui seul. La garder ici était une double
            // limite redondante qui ne pouvait que nuire — exactement la
            // cause du délai de ~15s trouvé plus tôt (remise à zéro
            // ponctuelle), et qui referait surface au moindre autre endroit
            // du code touchant cette même variable partagée. Supprimée
            // pour de bon plutôt que rafistolée.
            if (!liveInFlight.compareAndSet(false, true)) return;
            inLiveSample.set(true);
            try {
                try { ensureDigits(); } catch (Exception ignored) { return; }
                double scale = Math.pow(10, cachedDigits);
                // ✅ CORRIGÉ (28 août 2026, demande Paul — "j'ai des bugs un
                // peu partout" — UI figée sur CONNECTÉ pendant un vrai flow
                // en cours) — RÉGRESSION introduite par mon propre
                // correctif du 28 août ("un seul lecteur physique") : ce
                // tick rapide n'a JAMAIS lu delStatus/delCode lui-même — il
                // se contentait de RECOPIER lastTick.delStatus/delCode
                // (voir publishTickIfChanged plus bas). Tant que
                // api_deliveryJobGet()/requestLiveSample() faisaient encore
                // leur propre vraie lecture GET_DELIVERY_STATUS, ça
                // suffisait à garder ces valeurs fraîches. En les rendant
                // cache-only (pour éliminer la contention), j'ai supprimé
                // la SEULE source qui rafraîchissait réellement
                // delStatus/delCode — elles restaient figées sur la
                // première valeur capturée au début du flow, jamais
                // corrigées ensuite. Une lecture transitoire incorrecte à
                // ce moment-là (deliveryActive=0) restait donc figée pour
                // le reste de la livraison, faisant croire à
                // requestLiveSample() que le flow était terminé — d'où
                // l'UI bloquée sur CONNECTÉ pendant que le registre coulait
                // toujours (confirmé par pollJob qui, lui, continuait de
                // voir RUNNING_FLOWING). Lu ici, par le seul lecteur
                // physique restant, à chaque cycle — 3 lectures au lieu de
                // 2 par tick, cycle un peu plus long, mais correct.
                int dsDelStatus = (lastTick != null) ? lastTick.delStatus : 0;
                int dsDelCode   = (lastTick != null) ? lastTick.delCode   : 0;
                // ✅ CORRIGÉ (28 août 2026) — voir DELSTATUS_READ_EVERY_N_TICKS
                // plus haut. Cycle 0 (premier appel) inclus volontairement,
                // pour ne jamais démarrer sur une valeur d'une livraison
                // précédente.
                boolean doStatusRead = (fastTickCycleCount % DELSTATUS_READ_EVERY_N_TICKS) == 0;
                fastTickCycleCount++;
                if (doStatusRead) {
                    try {
                        int[] ds = lcpDeliveryStatus();
                        dsDelStatus = ds[0];
                        dsDelCode   = ds[1];
                    } catch (Exception ignored) {
                        // Repli sur la dernière valeur connue si cette lecture
                        // échoue ponctuellement — jamais pire qu'avant ce fix.
                    }
                }
                int g, n;
                try {
                    g = beI32(lcpGetField(FIELD_GROSS_COUNT));
                    n = beI32(lcpGetField(FIELD_NET_COUNT));
                } catch (Exception e) {
                    return;
                }
                double gross = g / scale;
                double net   = n / scale;
                lastFastReadOkMs = System.currentTimeMillis();   // le registre vient de répondre au cycle net/gross
                if (listener != null) listener.onLiveQty(net, gross);

                // ✅ AJOUTÉ (14 août 2026) — battement de cœur, indépendant
                // de publishTickIfChanged() (qui ne rappelle que sur
                // changement). Confirme au chauffeur, toutes les 2s même si
                // net/gross restent à zéro, que le registre vient tout juste
                // de répondre avec succès — distingue "en attente normale"
                // de "connexion morte", ce qui était impossible à l'œil
                // avant ce fix.
                long nowHb = System.currentTimeMillis();
                if (nowHb - lastHeartbeatMs >= HEARTBEAT_INTERVAL_MS) {
                    lastHeartbeatMs = nowHb;
                    if (listener != null) {
                        // ✅ CORRIGÉ (28 août 2026, demande Paul — "je ne
                        // veux pas voir le net/gross" dans la section
                        // Live) — le texte du heartbeat incluait net/gross
                        // en plus du statut, alors que net/gross a déjà
                        // son propre affichage (txtQtyNet/txtQtyGross).
                        // Ne renvoie plus que le statut de flow lui-même —
                        // identique au texte déjà utilisé ailleurs pour
                        // cette même transition, pour que le heartbeat ne
                        // produise PAS un texte différent quand rien n'a
                        // réellement changé (voir aussi le correctif côté
                        // RegisterTabFragment.onLiveStatus() qui n'appelle
                        // plus updateButtons() si le texte est identique).
                        // ✅ CORRIGÉ (28 août 2026, demande Paul — "on a
                        // (flow off - waiting progression) par
                        // intermittence... en attente d'ouverture de la
                        // vanne") — trouvé : ce texte (heartbeat, 2s) et
                        // celui du superviseur ("Flow OFF - waiting
                        // progression", 2.5s) alternaient par
                        // intermittence sur le même affichage Live, selon
                        // lequel des deux minuteurs se déclenchait en
                        // dernier. Celui-ci ne contenait jamais "FLOW
                        // OFF" — désactivant le bouton Terminer chaque
                        // fois qu'il gagnait la course (même bug que celui
                        // corrigé juste avant, mais depuis une source
                        // différente). Uniformisé — même texte que le
                        // superviseur pour cet état précis, une seule
                        // formulation possible, plus d'alternance ni de
                        // désactivation intermittente du bouton.
                        // 12 nov 2026 : « FLOW ON » ne se déduit plus du seul volume > 0 tant que CETTE instance n'a pas vu de débit
                        // (reprise après redémarrage/reconnexion) — c'est le bit « débit actif » du registre qui décide. Avant, le
                        // battement disait FLOW ON (volume > 0) pendant que le superviseur disait « waiting progression » : le LIVE
                        // alternait sans fin et le bouton Terminer clignotait.
                        boolean volumeLivre = net > 0.0001 || gross > 0.0001;
                        String etat = "LIVE: " + state.name()
                                + ((sawFlowOnOnce && volumeLivre)
                                    ? " (FLOW ON)"
                                    : " (Flow OFF - waiting progression)");
                        listener.onLiveStatus(etat);
                    }
                    // ✅ RETIRÉ (28 août 2026, demande Paul — "je ne veux
                    // plus") — diagnostic ajouté plus tôt aujourd'hui pour
                    // confirmer si la pile BT d'Android était la cause du
                    // plancher ~200-250ms. Réponse déjà obtenue et
                    // documentée (BT-LATENCY ~24-25ms — la pile BT n'est
                    // pas la cause ; la fragmentation des trames, voir
                    // BT-FRAGMENTS, l'était). Plus besoin de le mesurer en
                    // continu.
                }

                publishTickIfChanged(net, gross,
                    lastDevStatusKnown, lastPrnStatusKnown,
                    dsDelStatus,
                    dsDelCode,
                    state);
            } finally {
                inLiveSample.set(false);
                liveInFlight.set(false);
            }
        });
    }

    @Override
    public void requestLiveSample() {
        io.execute(() -> {
            if (isStopped()) return;
            long now = System.currentTimeMillis();
            if (now < liveNextAllowedMs) return;
            if (!liveInFlight.compareAndSet(false, true)) return;

            inLiveSample.set(true);
            try {
                int delStatus;
                int delCode;
                // ✅ CORRIGÉ (28 août 2026, demande Paul — "je ne veux
                // aucun appel autre que le running_flowing, pas de requête
                // sql, rien pentoute. je veux le plus fidèle possible du
                // registre pendant la livraison") — avant, retombait sur
                // sa PROPRE lecture GET_DELIVERY_STATUS dès que lastTick
                // dépassait 800ms — un 2e lecteur physique concurrent du
                // tick rapide (100ms sur LCR-II), exactement la contention
                // diagnostiquée le 27 août (logcat: net qui saute par
                // paliers irréguliers pendant RUNNING_FLOWING). Le tick
                // rapide tournant à 100ms, lastTick ne devrait jamais être
                // vieux de plus de ~100-200ms une fois le flow démarré —
                // retombe maintenant sur un simple SKIP de ce cycle
                // (retenté au prochain, SUPERVISION_INTERVAL_MS=2500ms
                // plus tard) plutôt que sur une lecture physique. Le tick
                // rapide reste le SEUL lecteur physique pendant le flow.
                LastTick freshTick = lastTick;
                if (freshTick == null) return;
                // Registre muet (Bluetooth coupé, plus aucune réponse) : lastTick est un CACHE, immobile faute de lectures — pas une
                // pause. Ni pause confirmée ni faux « signal vivant » : on laisse l'état tel quel, le tab déclare la perte de liaison.
                long ageLecture = lastFastReadOkMs > 0L ? System.currentTimeMillis() - lastFastReadOkMs : 0L;
                if (state == DeliveryState.RUNNING_FLOWING && ageLecture > SUPERVISION_DONNEES_MAX_AGE_MS) {   // le tick rapide ne tourne qu'en RUNNING_FLOWING
                    try { emitLog("[SUPERVISION] aucune lecture réussie depuis " + ageLecture
                        + " ms — pause non confirmée sur données périmées"); } catch (Throwable ignoredSup) {}
                    return;
                }
                delStatus = freshTick.delStatus;
                delCode = freshTick.delCode;

                boolean ticket = (delCode & DC_TICKET_PENDING) != 0;
                boolean flowBit = (delCode & DC_FLOW_ACTIVE) != 0;
                boolean active = (delCode & DC_DELIVERY_ACTIVE) != 0;

                if (!active) {
                    // ✅ AJOUTÉ (28 août 2026) — voir déclaration de
                    // consecutiveInactiveReads plus haut. N'agit qu'après
                    // INACTIVE_CONFIRM_COUNT lectures fraîches consécutives
                    // — une seule lecture "active=false" isolée est
                    // ignorée (probable glitch), sans jamais appeler
                    // setState(CONNECTED) prématurément.
                    consecutiveInactiveReads++;
                    if (consecutiveInactiveReads < INACTIVE_CONFIRM_COUNT) {
                        android.util.Log.w("DeliveryController",
                            "requestLiveSample: active=false ignoré ("
                            + consecutiveInactiveReads + "/" + INACTIVE_CONFIRM_COUNT
                            + " — pas encore confirmé, probable glitch de lecture)");
                        return;
                    }
                    liveResetBackoff();
                    setState(DeliveryState.CONNECTED);

                    if (listener != null) {
                        listener.onLiveStatus(ticket ? "LIVE: CONNECTED - Ticket pending" : "LIVE: CONNECTED - Ready");
                        listener.onFlowStability(false, false, 0L);
                    }

                    lastGrossRaw = -1;
                    lastNetRaw = -1;
                    flowOffStable = false;
                    sawFlowOnOnce = false;
                    reprisePauseReads = 0; reprisePauseSinceMs = 0L;
                    flowOffStartMs = 0L;
                    lastCountsChangeMs = 0L;
                    continueGraceUntilMs = 0L;

                    // ✅ TickBus: publish state/del changes even if quantities unknown
                    try {
                        LastTick prev = lastTick;
                        double net = (prev != null) ? prev.net : 0.0;
                        double gross = (prev != null) ? prev.gross : 0.0;
                        publishTickIfChanged(net, gross, -1, -1, delStatus, delCode, state);
                    } catch (Exception ignored) {}

                    return;
                }

                try { ensureDigits(); }
                catch (Exception e) { liveSoftSkip("ensureDigits", e); return; }

                // ✅ AJOUTÉ (28 août 2026) — active=true confirmé sur une
                // lecture fraîche : remet le compteur à zéro immédiatement,
                // pas seulement après INACTIVE_CONFIRM_COUNT lectures actives
                // — un seul "active=true" annule tout de suite le doute.
                consecutiveInactiveReads = 0;

                double scale = Math.pow(10, cachedDigits);

                // ✅ CORRIGÉ (28 août 2026, demande Paul) — faisait
                // toujours sa PROPRE lecture GET_FIELD net/gross, même
                // juste après avoir réutilisé delStatus/delCode de
                // lastTick ci-dessus (incohérent : moitié cache, moitié
                // lecture réelle, ET un 2e lecteur physique en plus du
                // tick rapide). freshTick porte déjà net/gross à la même
                // échelle (cachedDigits partagé avec le tick rapide) —
                // dérivé directement, aucune lecture physique ici non plus.
                int g = (int) Math.round(freshTick.gross * scale);
                int n = (int) Math.round(freshTick.net * scale);

                liveResetBackoff();
                long t = System.currentTimeMillis();
                int d = 0;
                if (lastGrossRaw >= 0 && lastNetRaw >= 0) {
                    d = Math.abs(g - lastGrossRaw) + Math.abs(n - lastNetRaw);
                }

                double netL = n / scale;
                double grossL = g / scale;

                if (listener != null) listener.onLiveQty(netL, grossL);

                // ✅ TickBus: publish on change (B+ includes delStatus/delCode + state; dev/prn best-effort via last known)
                publishTickIfChanged(netL, grossL, -1, -1, delStatus, delCode, state);

                if (d > 0) {
                    continueGraceUntilMs = 0L;
                    sawFlowOnOnce = true;
                    lastCountsChangeMs = t;
                    flowOffStable = false;
                    flowOffStartMs = 0L;
                    lastGrossRaw = g;
                    lastNetRaw = n;

                    if (listener != null) {
                        listener.onFlowStability(flowBit, false, 0L);
                        listener.onLiveStatus("LIVE: RUNNING_FLOWING (FLOW ON)");
                    }
                    setState(DeliveryState.RUNNING_FLOWING);
                    return;
                }

                if (!sawFlowOnOnce) {
                    // Le bit « débit actif » du registre reste levé tant que la livraison est en RUN (vu : dc=0x012D vanne fermée) :
                    // il ne prouve pas un débit physique. Seule preuve fiable : volume > 0 et compteurs immobiles.
                    if (netL > 0.0 || grossL > 0.0) {
                        if (reprisePauseSinceMs == 0L) reprisePauseSinceMs = t;
                        reprisePauseReads++;
                        if (reprisePauseReads >= REPRISE_PAUSE_READS && t - reprisePauseSinceMs >= REPRISE_PAUSE_MIN_MS) {
                            sawFlowOnOnce = true;                            // le registre dit : livraison active, volume > 0, pas de débit
                            lastCountsChangeMs = t - NO_FLOW_CONFIRM_MS;     // → pause confirmée tout de suite par le chemin normal ci-dessous
                            try { emitLog("[REPRISE-PAUSE] livraison reprise sans débit (registre : active, débit inactif, net="
                                + String.format(java.util.Locale.ROOT, "%.1f", netL) + "L) — " + reprisePauseReads
                                + " lectures concordantes → RUNNING_PAUSED (le débit rouvert reprend la livraison)"); } catch (Throwable ignoredLg) {}
                        }
                    } else {
                        reprisePauseReads = 0; reprisePauseSinceMs = 0L;
                    }
                }

                if (lastCountsChangeMs == 0L) lastCountsChangeMs = t;
                long age = t - lastCountsChangeMs;

                if (!sawFlowOnOnce) {
                    flowOffStable = false;
                    flowOffStartMs = 0L;

                    if (listener != null) {
                        listener.onFlowStability(flowBit, false, 0L);
                        listener.onLiveStatus("LIVE: RUNNING_FLOWING (Flow OFF - waiting progression)");
                    }

                    setState(DeliveryState.RUNNING_FLOWING);
                    lastGrossRaw = g;
                    lastNetRaw = n;
                    return;
                }

                if (flowOffStartMs == 0L) flowOffStartMs = lastCountsChangeMs;
                flowOffStable = age >= NO_FLOW_CONFIRM_MS;

                long now2 = System.currentTimeMillis();
                if (continueGraceUntilMs > now2) {
                    // ✅ RETIRÉ (28 août 2026, demande Paul — "si on
                    // corrige le bouton terminer... on a plus besoin du
                    // décompte juste le comportement actuel") — le vrai
                    // problème était le bouton Terminer, pas l'absence
                    // d'un décompte visible. Une fois le bouton corrigé
                    // (comparaison insensible à la casse sur "FLOW OFF"),
                    // le comportement d'affichage d'origine suffit.
                    if (listener != null) {
                        listener.onFlowStability(flowBit, false, age);
                        listener.onLiveStatus("LIVE: RUNNING_FLOWING (Flow OFF - waiting progression)");
                    }
                    setState(DeliveryState.RUNNING_FLOWING);
                    lastGrossRaw = g;
                    lastNetRaw = n;
                    return;
                }

                if (listener != null) {
                    listener.onFlowStability(flowBit, flowOffStable, age);
                    listener.onLiveStatus(flowOffStable
                            ? "LIVE: RUNNING_PAUSED (FLOW OFF confirmed)"
                            : "LIVE: RUNNING_FLOWING (FLOW OFF - confirming...)");
                }

                // ✅ Arrêter boucle live dès que flow off stable — APK fluide
                if (flowOffStable && liveTickFuture != null) {
                    liveTickFuture.cancel(false);
                    liveTickFuture = null;
                }

                if (flowOffStable) setState(DeliveryState.RUNNING_PAUSED);
                else setState(DeliveryState.RUNNING_FLOWING);

                // ✅ AJOUTÉ (13 août 2026, demande Paul — "si le preset est
                // atteint il doit terminer automatiquement sinon permettre
                // par le bouton continuer") — même logique que celle déjà
                // utilisée dans api_deliveryJobGet()/DeepLinkHandler
                // (presetReached), appliquée ici universellement puisque
                // cette méthode tourne maintenant systématiquement pendant
                // RUNNING_FLOWING (voir supervisionFuture dans setState),
                // peu importe si la livraison vient du deep link ou des
                // boutons locaux du tab.
                if (flowOffStable) {
                    ApiJob curJob = (lastActiveJobId != null) ? apiJobs.get(lastActiveJobId) : null;
                    if (curJob != null) {
                        double tol = 1.0 / scale;
                        boolean presetReached = (netL >= (curJob.presetNetL_applied - tol));
                        if (presetReached) {
                            emitLog("[AUTO] Flow arrêté + preset atteint ("
                                + String.format(java.util.Locale.ROOT, "%.2f/%.2f", netL, curJob.presetNetL_applied)
                                + "L) — fin automatique de livraison");
                            endDelivery();
                        } else if (listener != null) {
                            listener.onLog("[AUTO] Flow arrêté, preset NON atteint ("
                                + String.format(java.util.Locale.ROOT, "%.2f/%.2f", netL, curJob.presetNetL_applied)
                                + "L) — en attente de CONTINUER ou TERMINER (opérateur)");
                        }
                    }
                }

                lastGrossRaw = g;
                lastNetRaw = n;

            } finally {
                inLiveSample.remove();
                liveInFlight.set(false);
            }
        });
    }

    private void liveResetBackoff() {
        liveBackoffMs = LIVE_BASE_MS;
        liveNextAllowedMs = 0L;
        consecutiveLiveSoftSkips = 0;
    }

    private void liveBackoffStep(String reason) {
        long now = System.currentTimeMillis();
        liveBackoffMs = Math.min(LIVE_MAX_MS, Math.max(LIVE_BASE_MS, liveBackoffMs * 2));
        liveNextAllowedMs = now + liveBackoffMs;
        if (now - liveLastSkipLogMs >= LIVE_LOG_THROTTLE_MS) {
            emitLog(reason + " (backoff=" + liveBackoffMs + "ms)");
            liveLastSkipLogMs = now;
        }
    }

    private void liveSoftSkip(String opName, Exception e) {
        String m = (e.getMessage() != null) ? e.getMessage() : "";
        consecutiveLiveSoftSkips++;
        android.util.Log.w("DeliveryController", "liveSoftSkip [" + opName + "]: \"" + m
                + "\" — consécutifs=" + consecutiveLiveSoftSkips + "/" + MAX_CONSECUTIVE_LIVE_SOFT_SKIPS);
        // ✅ FIX : émis aussi dans le log DU TAB (emitLog → listener.onLog),
        // pas seulement logcat — sans ça, invisible pour qui regarde le
        // panneau de log intégré à l'app plutôt qu'un logcat externe.
        emitLog("[LIVE] soft-skip #" + consecutiveLiveSoftSkips + "/" + MAX_CONSECUTIVE_LIVE_SOFT_SKIPS
                + " (" + opName + "): " + m);
        if (consecutiveLiveSoftSkips >= MAX_CONSECUTIVE_LIVE_SOFT_SKIPS) {
            android.util.Log.w("DeliveryController", "liveSoftSkip: seuil atteint — escalade vers shutdown(true) (vraie déconnexion)");
            emitLog("[LIVE] ⚠️ Seuil atteint (" + MAX_CONSECUTIVE_LIVE_SOFT_SKIPS + " échecs consécutifs) — déconnexion déclarée, reconnexion nécessaire");
            consecutiveLiveSoftSkips = 0;
            shutdown(true);
            return;
        }
        liveBackoffStep("[LIVE] soft-skip " + opName + ": " + m);
    }

    @Override
    public void requestLiveSnapshot() {
        io.execute(() -> {
            if (isStopped()) return;
            try {
                FullStatus fs = readFullStatus("SNAP/full");

                // keep last known dev/prn for B+ tick bus
                lastDevStatusKnown = fs.devStatus;
                lastPrnStatusKnown = fs.prnStatus;

                if (listener != null) {
                    listener.onLiveStatus(fs.ticketPending ? "LIVE: CONNECTED - Ticket pending" : "LIVE: CONNECTED - Ready");
                }

                // publish state/ds/dc (net/gross unchanged)
                try {
                    LastTick prev = lastTick;
                    double net = (prev != null) ? prev.net : 0.0;
                    double gross = (prev != null) ? prev.gross : 0.0;
                    publishTickIfChanged(net, gross, fs.devStatus, fs.prnStatus, fs.delStatus, fs.delCode, state);
                } catch (Exception ignored) {}

            } catch (Exception e) {
                handleIoFailure("requestLiveSnapshot", e);
            }
        });
    }

    // =========================
    // Full status
    // =========================
    private static final class FullStatus {
        final int devStatus;
        final int prnStatus;
        final int delStatus;
        final int delCode;
        final boolean ticketPending;
        final boolean flowActive;
        final boolean deliveryActive;

        FullStatus(LcpLink.MachineStatus ms, int delStatus, int delCode) {
            this(ms.devStatus, ms.prnStatus, delStatus, delCode);
        }

        // ✅ AJOUTÉ (13 août 2026) — variante sans appel GET_MACHINE_STATUS,
        // pour readFullStatus() pendant RUNNING_FLOWING/RUNNING_PAUSED
        // (voir commentaire dans readFullStatus()).
        FullStatus(int devStatus, int prnStatus, int delStatus, int delCode) {
            this.devStatus = devStatus;
            this.prnStatus = prnStatus;
            this.delStatus = delStatus;
            this.delCode = delCode;
            this.ticketPending = (delCode & DC_TICKET_PENDING) != 0;
            this.flowActive = (delCode & DC_FLOW_ACTIVE) != 0;
            this.deliveryActive = (delCode & DC_DELIVERY_ACTIVE) != 0;
        }
    }

    private FullStatus readFullStatus(String ctx) throws Exception {
        // ✅ FIX (13 août 2026, demande Paul — "il n'est pas nécessaire
        // pendant le running_flowing") — confirmé : le script Python de
        // référence (lcr_bench.py) suit une livraison complète sur ce même
        // registre avec seulement GET_DELIVERY_STATUS + GET_FIELD, JAMAIS
        // GET_MACHINE_STATUS — et n'a aucun trouble. Dans tous les logs
        // d'aujourd'hui, sans exception, msg=0x23 (GET_MACHINE_STATUS) est
        // la seule commande qui traîne systématiquement 2.5-4s — jamais
        // 0x28/0x20. Pendant RUNNING_FLOWING/RUNNING_PAUSED, on n'a plus
        // besoin d'interroger le registre pour devStatus/prnStatus : on
        // réutilise la dernière valeur connue (lastDevStatusKnown/
        // lastPrnStatusKnown, déjà mis à jour partout où readFullStatus()
        // est appelée). delStatus/delCode restent lus en direct via
        // GET_DELIVERY_STATUS — c'est ce champ, pas devStatus/prnStatus,
        // qui porte la vraie logique de flow (retour d'air, ticket pending,
        // deliveryActive/flowActive).
        if (state == DeliveryState.RUNNING_FLOWING || state == DeliveryState.RUNNING_PAUSED) {
            int[] ds = lcpDeliveryStatus();
            int dev = (lastDevStatusKnown >= 0) ? lastDevStatusKnown : 0;
            int prn = (lastPrnStatusKnown >= 0) ? lastPrnStatusKnown : 0;
            return new FullStatus(dev, prn, ds[0], ds[1]);
        }
        LcpLink.MachineStatus ms = lcpMachineStatus();
        int[] ds = lcpDeliveryStatus();
        return new FullStatus(ms, ds[0], ds[1]);
    }

    private FullStatus safeReadFullStatusNoThrow() {
        try { return readFullStatus("safe"); }
        catch (Exception e) { return null; }
    }

    private void doAlignOrRecoverFull() throws Exception {
        // ✅ FIX (13 août 2026, demande Paul — "resolve doit nous ramener à
        // l'état actuel du registre") — readFullStatus() saute
        // GET_MACHINE_STATUS et réutilise le cache dès que l'état interne
        // dit déjà RUNNING_FLOWING/RUNNING_PAUSED (fix du 13 août pour le
        // tick/poll normal). Mais RESOLVE existe précisément pour les cas
        // où l'état interne pourrait être FAUX — c'est tout son but,
        // ramener la vraie vérité du registre. Utiliser le cache ici irait
        // à l'encontre de sa raison d'être. Lecture forcée, toujours
        // fraîche, peu importe l'état courant.
        LcpLink.MachineStatus msForced = lcpMachineStatus();
        int[] dsForced = lcpDeliveryStatus();
        FullStatus fs = new FullStatus(msForced, dsForced[0], dsForced[1]);

        // keep last known dev/prn for B+ tick bus
        lastDevStatusKnown = fs.devStatus;
        lastPrnStatusKnown = fs.prnStatus;

        // publish state/ds/dc changes quickly (net/gross unchanged here)
        try {
            LastTick prev = lastTick;
            double net = (prev != null) ? prev.net : 0.0;
            double gross = (prev != null) ? prev.gross : 0.0;
            publishTickIfChanged(net, gross, fs.devStatus, fs.prnStatus, fs.delStatus, fs.delCode, state);
        } catch (Exception ignored) {}

        if (fs.ticketPending) {
            clearTicketPendingSafeForAlign();
            // ✅ FIX (13 août 2026) — même raison que plus haut : après
            // résolution du ticket, RESOLVE doit revalider contre la vraie
            // réponse du registre, pas contre un cache potentiellement
            // périmé de l'état qu'on vient tout juste de corriger.
            LcpLink.MachineStatus msForced2 = lcpMachineStatus();
            int[] dsForced2 = lcpDeliveryStatus();
            fs = new FullStatus(msForced2, dsForced2[0], dsForced2[1]);

            lastDevStatusKnown = fs.devStatus;
            lastPrnStatusKnown = fs.prnStatus;
        }

        if (fs.deliveryActive && !fs.flowActive) {
            setState(DeliveryState.RUNNING_PAUSED);
            if (listener != null) listener.onLiveStatus("LIVE: RUNNING_PAUSED (recovered)");
            return;
        }
        if (fs.deliveryActive && fs.flowActive) {
            setState(DeliveryState.RUNNING_FLOWING);
            if (listener != null) listener.onLiveStatus("LIVE: RUNNING_FLOWING (recovered)");
            return;
        }

        setState(DeliveryState.CONNECTED);
        if (listener != null) {
            listener.onLiveStatus(fs.ticketPending ? "LIVE: CONNECTED - Ticket pending" : "LIVE: CONNECTED - Ready");
        }
    }

    private void clearTicketPendingSafeForAlign() throws Exception {
        // ✅ FIX (13 août 2026, demande Paul — "tu as réintroduit des
        // blocages pourquoi") — trouvé : cette méthode n'avait jamais reçu
        // le bypass "TicketRequired=2" ajouté le 11 août à sa méthode sœur
        // waitTicketPendingClearedOrTimeout(). Sur un registre où
        // TicketRequired(#37)=2 (jamais imprimer — confirmé sur CE
        // registre), ticketPending ne se vide JAMAIS par impression — donc
        // la boucle plus bas tournait le plein TICKET_DEVICE_LOOP_MS (30s),
        // martelant GET_MACHINE_STATUS toutes les 200ms, à CHAQUE armement
        // de livraison (doAlignOrRecoverFull() est appelée automatiquement
        // dès que ticketPending0 est vrai — ligne ~3402). Invisible avant
        // le logging du 13 août — maintenant visible et corrigée, même
        // logique que le bypass existant.
        // ✅ AJOUTÉ (28 août 2026, demande Paul — "il faut trouver
        // pourquoi") — logs DIAG-HANG avant/après chaque appel LCP de
        // cette fonction, pour localiser précisément un futur blocage —
        // la dernière ligne visible sans son "après" identifiera l'appel
        // coincé.
        android.util.Log.i("DIAG-HANG", "clearTicketPendingSafeForAlign: entrée, appel isTicketRequiredNeverPrint()");
        boolean bypass = isTicketRequiredNeverPrint();
        android.util.Log.i("DIAG-HANG", "clearTicketPendingSafeForAlign: isTicketRequiredNeverPrint() = " + bypass);
        if (bypass) {
            emitLog("[ALIGN-A] TicketRequired=2 (jamais imprimer) — attente de 30s sautée "
                + "(ticketPending ne se videra jamais par conception)");
            ticketPrintInFlight.set(false);
            ticketPrintStartMs = 0L;
            return;
        }

        try {
            android.util.Log.i("DIAG-HANG", "clearTicketPendingSafeForAlign: AVANT lcpMachineStatus() #1");
            LcpLink.MachineStatus ms0 = lcpMachineStatus();
            android.util.Log.i("DIAG-HANG", "clearTicketPendingSafeForAlign: APRÈS lcpMachineStatus() #1 — delCode=0x" + Integer.toHexString(ms0.delCode));
            if ((ms0.delCode & DC_TICKET_PENDING) == 0) {
                ticketPrintInFlight.set(false);
                ticketPrintStartMs = 0L;
                return;
            }
        } catch (Exception e) {
            android.util.Log.w("DIAG-HANG", "clearTicketPendingSafeForAlign: EXCEPTION lcpMachineStatus() #1 — " + e.getMessage());
        }

        long now = System.currentTimeMillis();
        if (ticketPrintInFlight.compareAndSet(false, true)) {
            ticketPrintStartMs = now;
            try {
                android.util.Log.i("DIAG-HANG", "clearTicketPendingSafeForAlign: AVANT lcpIssueCommand(CMD_PRINT_LAST_TICKET)");
                lcpIssueCommand(CMD_PRINT_LAST_TICKET);
                android.util.Log.i("DIAG-HANG", "clearTicketPendingSafeForAlign: APRÈS lcpIssueCommand(CMD_PRINT_LAST_TICKET)");
            } catch (Exception e) {
                android.util.Log.w("DIAG-HANG", "clearTicketPendingSafeForAlign: EXCEPTION lcpIssueCommand — " + e.getMessage());
                ticketPrintInFlight.set(false);
                ticketPrintStartMs = 0L;
                throw e;
            }
        } else {
            if (ticketPrintStartMs <= 0L) ticketPrintStartMs = now;
        }

        long deadline = ticketPrintStartMs + TICKET_DEVICE_LOOP_MS;
        android.util.Log.i("DIAG-HANG", "clearTicketPendingSafeForAlign: entrée boucle, deadline dans " + (deadline - System.currentTimeMillis()) + "ms");
        int loopIter = 0;
        while (!isStopped() && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(200); } catch (InterruptedException ignored) {}
            loopIter++;
            try {
                if (loopIter % 5 == 0) android.util.Log.i("DIAG-HANG", "clearTicketPendingSafeForAlign: AVANT lcpMachineStatus() boucle iter=" + loopIter);
                LcpLink.MachineStatus ms = lcpMachineStatus();
                if (loopIter % 5 == 0) android.util.Log.i("DIAG-HANG", "clearTicketPendingSafeForAlign: APRÈS lcpMachineStatus() boucle iter=" + loopIter + " delCode=0x" + Integer.toHexString(ms.delCode));
                if ((ms.delCode & DC_TICKET_PENDING) == 0) {
                    ticketPrintInFlight.set(false);
                    ticketPrintStartMs = 0L;
                    android.util.Log.i("DIAG-HANG", "clearTicketPendingSafeForAlign: ticketPending vidé après " + loopIter + " itérations");
                    return;
                }
            } catch (Exception e) {
                android.util.Log.w("DIAG-HANG", "clearTicketPendingSafeForAlign: EXCEPTION lcpMachineStatus() boucle iter=" + loopIter + " — " + e.getMessage());
            }
        }

        android.util.Log.w("DIAG-HANG", "clearTicketPendingSafeForAlign: sortie boucle par timeout/stopped après " + loopIter + " itérations (isStopped=" + isStopped() + ")");
        ticketPrintInFlight.set(false);
        ticketPrintStartMs = 0L;
    }

    // =========================
    // ✅ SAFE PRINT helper (PRINT ONCE -> WAIT -> TIMEOUT)
    // =========================
    /**
     * Envoie CMD_PRINT_LAST_TICKET UNE fois (idempotent) puis attend que DC_TICKET_PENDING retombe à 0.
     * @return true si ticketPending cleared, false si timeout (ou transport fermé).
     */
    private boolean waitTicketPendingClearedOrTimeout(String ctx) {
        if (isStopped()) return false;

        // ✅ FIX CRITIQUE (11 août 2026, demande Paul — "si on a l'option 2
        // [TicketRequired=2, jamais imprimer], on doit ignorer ce statut
        // d'impression") — sans ce contrôle, cette méthode envoie
        // CMD_PRINT_LAST_TICKET puis attend jusqu'à 30 SECONDES que
        // ticketPending se vide — ce qui n'arrivera JAMAIS si l'impression
        // est désactivée par conception (confirmé aujourd'hui : 4 tests
        // séparés, prnStatus=0x40 permanent, aucune impression possible).
        // Chaque appel interne à lcpMachineStatus() profite aussi du
        // nouveau sondage 0x7D, ajoutant encore plus de délai réel par
        // itération — cette boucle inutile était probablement une grande
        // partie du lag observé pendant une vraie livraison.
        if (isTicketRequiredNeverPrint()) {
            emitLog("[TICKET] TicketRequired=2 (jamais imprimer) — attente de 30s sautée, "
                + "impression désactivée par conception (ctx=" + ctx + ")");
            // ✅ FIX CRITIQUE (11 août 2026, demande Paul — "je voulais
            // l'implémenter pour le trouble de l'impression, as-tu fait
            // ça") — branché ici, exactement là où le problème
            // d'impression se manifeste. Avant de simplement contourner
            // l'attente, on tente une vraie annulation de la requête
            // coincée en file (probablement liée à l'impression, vu le
            // contexte) — le résultat est loggé en clair dans Support,
            // avec le rc décodé ET l'état de TicketRequired pour permettre
            // une vraie corrélation.
            try { tenterAbortRequestAvecContexte("waitTicketPendingClearedOrTimeout/" + ctx); }
            catch (Exception ignored) {}
            ticketPrintInFlight.set(false);
            ticketPrintStartMs = 0L;
            return true;
        }

        // 0) Déjà clean ?
        try {
            LcpLink.MachineStatus ms0 = lcpMachineStatus();
            if ((ms0.delCode & DC_TICKET_PENDING) == 0) {
                ticketPrintInFlight.set(false);
                ticketPrintStartMs = 0L;
                return true;
            }
        } catch (Exception ignored) {}

        long now = System.currentTimeMillis();

        // 1) PRINT une seule fois (idempotent)
        if (ticketPrintInFlight.compareAndSet(false, true)) {
            ticketPrintStartMs = now;
            try {
                emitLog("[TICKET] PRINT_LAST_TICKET sent (ctx=" + ctx + ")");
                lcpIssueCommand(CMD_PRINT_LAST_TICKET);
            } catch (Exception e) {
                ticketPrintInFlight.set(false);
                ticketPrintStartMs = 0L;
                emitLog("[TICKET] PRINT send failed (ctx=" + ctx + "): " + safeMsg(e));
                return false;
            }
        } else {
            // déjà en cours -> attente seulement
            if (ticketPrintStartMs <= 0L) ticketPrintStartMs = now;
        }

        // 2) WAIT until cleared or timeout
        long deadline = ticketPrintStartMs + TICKET_DEVICE_LOOP_MS;

        while (!isStopped() && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(250); } catch (InterruptedException ignored) {}

            try {
                LcpLink.MachineStatus ms = lcpMachineStatus();
                if ((ms.delCode & DC_TICKET_PENDING) == 0) {
                    emitLog("[TICKET] ticketPending cleared (ctx=" + ctx + ")");
                    ticketPrintInFlight.set(false);
                    ticketPrintStartMs = 0L;
                    return true;
                }
            } catch (Exception ignored) {}
        }

        emitLog("[TICKET] PRINT TIMEOUT (ctx=" + ctx + ")");
        ticketPrintInFlight.set(false);
        // keep ticketPrintStartMs for diagnostics
        return false;
    }


    /** Lit Field #37 (TicketRequired_WM) une seule fois par session, mise
     *  en cache. Retourne true si valeur=2 ("jamais imprimer"). Best-effort
     *  — si la lecture échoue, retourne false (comportement d'avant,
     *  prudent : ne suppose jamais que l'impression est désactivée sans
     *  confirmation réelle). */
    // ✅ AJOUTÉ (2 sept 2026, demande Paul — "si l'impression est
    // obligatoire on attend la fin de la livraison pour avoir le
    // ticket_number, si l'impression n'est pas obligatoire tu utilises
    // comme ticket_number le sales_number") — expose isTicketRequiredNeverPrint()
    // publiquement pour permettre une vraie décision binaire AVANT
    // l'armement, plutôt que de tester le résultat de
    // api_readTicketNo23Frais() (jamais vide, à cause de son propre
    // repli horodatage interne — teste toujours faux).
    public boolean api_isTicketRequiredNeverPrint() {
        return isTicketRequiredNeverPrint();
    }

    private boolean isTicketRequiredNeverPrint() {
        if (cachedTicketRequired < 0) {
            try {
                // ✅ AJOUTÉ (28 août 2026, demande Paul — "il faut trouver
                // pourquoi") — log avant/après ce lcpGetField(37) précis.
                // Si un blocage se reproduit, la DERNIÈRE ligne visible
                // dans le log (celle d'AVANT, sans son "après" correspondant)
                // identifiera exactement quel appel LCP reste coincé — ici,
                // ou plus loin dans clearTicketPendingSafeForAlign().
                android.util.Log.i("DIAG-HANG", "isTicketRequiredNeverPrint: AVANT lcpGetField(37)");
                byte[] raw = lcpGetField(37);
                android.util.Log.i("DIAG-HANG", "isTicketRequiredNeverPrint: APRÈS lcpGetField(37) — raw=" + (raw != null ? raw.length + " octets" : "null"));
                if (raw != null && raw.length >= 1) {
                    cachedTicketRequired = raw[0] & 0xFF;
                }
            } catch (Exception e) {
                android.util.Log.w("DIAG-HANG", "isTicketRequiredNeverPrint: EXCEPTION lcpGetField(37) — " + e.getMessage());
                return false; // lecture échouée — ne pas supposer, comportement prudent d'avant
            }
        }
        return cachedTicketRequired == 2;
    }

    /** ✅ AJOUTÉ (11 août 2026, demande Paul — "on veut le savoir dans le
     *  log que ça a été annulé, et si c'est lié à l'impression, si l'option
     *  d'impression est toujours 2") — tente Abort Request (0x7E) sur la
     *  requête actuellement en file, logue le résultat en clair dans
     *  Support avec le contexte complet : le code de retour décodé, ET
     *  l'état actuel de TicketRequired (#37) pour pouvoir corréler
     *  directement si le blocage est bien lié à l'impression désactivée. */
    public void tenterAbortRequestAvecContexte(String ctx) {
        boolean ticketRequiredNeverPrint = false;
        try { ticketRequiredNeverPrint = isTicketRequiredNeverPrint(); } catch (Exception ignored) {}
        final boolean printDisabled = ticketRequiredNeverPrint;
        try {
            int rc = withLcpLock(() -> ((com.pa.lcr.lcp.LcpLink) link).opAbortRequest());
            String rcDecode;
            switch (rc) {
                case 0x28: rcDecode = "ANNULÉE AVEC SUCCÈS"; break; // 40 déc
                case 0x29: rcDecode = "annulation encore en cours de traitement"; break; // 41 déc
                case 0x2A: rcDecode = "TROP AVANCÉE POUR ÊTRE ANNULÉE"; break; // 42 déc
                case 0x27: rcDecode = "aucune requête en file à annuler"; break; // 39 déc
                case 0x00: rcDecode = "OK (aucune file active)"; break;
                default: rcDecode = "code non documenté";
            }
            emitLog("[ABORT-REQUEST] ctx=" + ctx + " rc=0x" + Integer.toHexString(rc)
                + " (" + rcDecode + ") | TicketRequired=2 (jamais imprimer)="
                + printDisabled + (printDisabled
                    ? " — si annulée avec succès, ça confirme le lien direct avec l'impression désactivée"
                    : " — impression toujours active/requise, interprétation différente"));
        } catch (Exception e) {
            emitLog("[ABORT-REQUEST] ctx=" + ctx + " ERR: " + e.getMessage()
                + " | TicketRequired=2 (jamais imprimer)=" + printDisabled);
        }
    }

    private void clearTicketPendingLoop() {
        // ✅ SAFE: PRINT ONCE then WAIT for register confirmation
        waitTicketPendingClearedOrTimeout("legacy/clearTicketPendingLoop");
    }

    // =========================
    // Retry helper
    // =========================
    private interface IoSupplier<T> { T get() throws Exception; }

    private <T> T retryUntilDeadline(long deadlineMs, String step, IoSupplier<T> op) throws Exception {
        Exception last = null;
        while (System.currentTimeMillis() < deadlineMs) {
            if (isStopped()) throw new IllegalStateException("Transport closed");
            try {
                return op.get();
            } catch (Exception e) {
                last = e;
                String m = (e.getMessage() != null) ? e.getMessage() : "";
                boolean retryable = m.contains("Queued timeout") || m.contains("Timeout waiting LCP response");
                boolean hardFatal =
                        m.contains("Transport closed") ||
                        m.contains("Error writing") ||
                        m.contains("rc=-1") ||
                        m.contains("Connection closed");

                if (hardFatal) throw e;
                if (!retryable) throw e;

                

// ✅ REPRO: retry (best-effort)
try {
    JSONObject d = new JSONObject();
    safeJsonPut(d, "step", step);
    safeJsonPut(d, "err", m);
    safeJsonPut(d, "media", resolveActiveMedia());
    safeJsonPut(d, "transport_key", (link != null) ? link.getTransportKey() : JSONObject.NULL);
    reproEvent(DeliveryLogStore.LEVEL_WARN, "RETRY", "Retry step", d);
} catch (Exception ignored) {}

softResync("retry/" + step);

                try { Thread.sleep(START_RETRY_POLL_MS); } catch (InterruptedException ignored) {}
            }
        }
        if (last != null) throw last;
        return null;
    }

    // =========================
    // Protocol helpers
    // =========================
    // ✅ FIX architecture : la précision décimale est désormais une
    // responsabilité du Link (LcpLink lit FIELD_DECIMALS à chaque appel,
    // Lc3Link retourne une valeur fixe connue — voir getDecimalDigits()
    // dans chaque classe). DeliveryController ne fait plus AUCUNE
    // supposition générique sur le protocole — il délègue entièrement et
    // se contente de mettre le résultat en cache pour éviter des lectures
    // répétées inutiles sur LCR-II. Chaque sous-classe garantit un résultat
    // correct par elle-même, peu importe son mécanisme interne.
    private void ensureDigits() throws Exception {
        // ✅ RETIRÉ (28 août 2026, demande Paul — "est-ce que ces lignes
        // sont nécessaires maintenant") — ce log confirmait indéfiniment
        // "toujours en cache", à chaque tick, sans jamais rien faire —
        // aucune valeur diagnostique après les premières secondes de
        // toute session. Le early-return lui-même reste inchangé.
        if (cachedDigits >= 0) {
            return;
        }
        cachedDigits = link.getDecimalDigits();
        android.util.Log.i("DeliveryController", "ensureDigits: link.getDecimalDigits() (" + link.getClass().getSimpleName()
                + ") → cachedDigits=" + cachedDigits + " (scale=" + Math.pow(10, cachedDigits) + ")");
    }

    private void writePresetNet_WithCacheOrFallback(double preset) throws Exception {
        int digits = cachedDigits;
        if (digits < 0) digits = 1;
        int scale = (int) Math.pow(10, digits);

        // ✅ preset=0 → plein complet — ne pas écrire de preset sur le registre
        // Le LCR-II utilisera son propre preset max ou sera arrêté manuellement
        if (preset <= 0.0) {
            android.util.Log.i("DeliveryController",
                "writePresetNet: preset=0 → PLEIN COMPLET — aucune écriture sur FIELD_PRESET_NET");
            return;
        }

        int value = (int) Math.round(preset * scale);
        android.util.Log.i("DeliveryController",
            "writePresetNet: preset=" + preset + "L → value=" + value);

        byte[] buf = new byte[] {
                (byte) (value >> 24),
                (byte) (value >> 16),
                (byte) (value >> 8),
                (byte) value
        };
        lcpSetField(FIELD_PRESET_NET, buf);
    }

    private int decimalsDigits(int idx) {
        switch (idx) {
            case 0: return 2;
            case 1: return 1;
            case 2: return 0;
            case 3: return 3;
            default: return 2;
        }
    }

    private int beI32(byte[] b) {
        if (b == null || b.length < 4) return 0;
        return ((b[0] & 0xFF) << 24) |
                ((b[1] & 0xFF) << 16) |
                ((b[2] & 0xFF) << 8) |
                (b[3] & 0xFF);
    }

    private String decodeAzString(byte[] b) {
        if (b == null || b.length == 0) return "";
        String s = new String(b, StandardCharsets.UTF_8);
        int nul = s.indexOf('\0');
        if (nul >= 0) s = s.substring(0, nul);
        return s.trim();
    }

    // -------- U32 helpers --------
    private String readU32FieldAsDecString(int field) throws Exception {
        byte[] raw = lcpGetField(field);
        // ✅ AJOUTÉ (21 oct 2026) — diagnostic seulement (comportement inchangé) : beI32() transforme une réponse
        // vide/courte en 0, indiscernable d'un vrai 0. Trace la vraie cause quand une lecture #22/#23 est ratée.
        if (raw == null || raw.length < 4) {
            android.util.Log.w("DeliveryController", "readU32FieldAsDecString: champ #" + field
                + " — réponse " + (raw == null ? "null" : ("courte (" + raw.length + " octets)")) + " lue comme 0");
            try { com.pa.lcr.lcp.log.LogBus.api(resolveLcpNode(), "[LCP-LECTURE] champ #" + field + " — réponse "
                + (raw == null ? "null" : ("courte (" + raw.length + " octets)")) + " lue comme 0 (lecture probablement ratée)"); } catch (Exception ignored) {}
        }
        long u = beI32(raw) & 0xFFFFFFFFL;
        return String.valueOf(u);
    }

    // ✅ AJOUTÉ (28 août 2026, demande Paul — "il devrait quand même
    // retrouver le nom du fichier comme les autres tout est là pour
    // l'avoir") — wrapper public pour permettre une lecture FRAÎCHE et
    // DIRECTE du ticket (avec le repli sale_number déjà intégré dans
    // readTicketNo23() lui-même), au lieu de dépendre uniquement d'un
    // cache (lastKnownTicketNo) qui pourrait ne jamais avoir été rempli
    // — notamment si une annulation arrive très tôt, avant le premier
    // onTicketInfo(). Best-effort — retourne "" plutôt que de propager
    // l'exception, pour ne jamais bloquer l'appelant.
    public String api_readTicketNo23Frais() {
        try {
            // ✅ CORRIGÉ (25 sept 2026, demande Paul — "j'ai aussi perdu
            // le bon ticket_number/sale_number" — confirmé par log réel :
            // le déclencheur 1 a lu "286" (valeur périmée de l'armement)
            // alors que le battement générique, au même instant, montrait
            // déjà correctement "287") — trouvé le conflit exact : cette
            // fonction, malgré son nom ("Frais"), appelait readTicketNo23()
            // — la version mise en cache PENDANT RUNNING_FLOWING (mon
            // propre correctif plus tôt ce soir, pour arrêter les lectures
            // répétées de pollJobUntilDone). Si l'état vient tout juste de
            // basculer à RUNNING_FLOWING au moment de cet appel (le
            // déclencheur 1 s'exécute précisément à cette transition), le
            // cache retournait la valeur périmée au lieu d'une vraie
            // lecture — contraire au but même de cette fonction. Appelle
            // maintenant directement la version non mise en cache — un
            // appel isolé, unique, pas le sondage répété que le cache visait
            // à éliminer.
            return readTicketNo23Uncached();
        } catch (Exception e) {
            // ✅ AJOUTÉ (28 août 2026) — log la vraie cause au lieu de
            // l'avaler silencieusement — nécessaire pour diagnostiquer
            // pourquoi ce repli revient vide malgré readTicketNo23()
            // confirmée fonctionnelle quelques centaines de ms avant/après
            // dans le même log (voir DIAG-TICKET côté appelant).
            android.util.Log.w("DIAG-TICKET", "api_readTicketNo23Frais() EXCEPTION: "
                + e.getClass().getSimpleName() + " — " + e.getMessage());
            return "";
        }
    }

    // ✅ AJOUTÉ (18 sept 2026, demande Paul — "il faut vraiment avoir à
    // running_flowing le bon numéro, on ne peut pas reconstruire un
    // ticket sur des erreurs") — trouvé la VRAIE cause de la valeur
    // périmée qui persistait dans le snapshot brut (payload_complet)
    // tout au long de RUNNING_FLOWING, même après la correction BD
    // post-Continue : api_deliveryJobGet() (ligne ~4993) ne relit
    // job.ticketNo/job.saleNo QUE si vides — "lu une seule fois par
    // job, jamais relu une fois capturé" (voir ce commentaire plus
    // haut). Si la toute première lecture a eu lieu avant que le
    // registre n'avance réellement SaleNumber pour CETTE livraison
    // (donc à l'armement, avant Continue), cette valeur périmée reste
    // figée pour TOUTE la durée du job — peu importe combien de fois
    // l'app sonde ensuite. La correction BD (DeepLinkHandler) ne
    // touchait jamais ce job en mémoire (apiJobs), séparé de la BD.
    // Ce wrapper public force job.ticketNo ET job.saleNo à se
    // relire réellement pour CE jobId précis — appelé juste après un
    // Continue réussi, une seule fois, pour que TOUT snapshot ultérieur
    // (y compris pendant RUNNING_FLOWING, pas seulement à la toute fin)
    // reflète la vraie valeur, sans jamais reconstruire/corriger après
    // coup.
    // ✅ AJOUTÉ (25 sept 2026, demande Paul) — appelée dès le début
    // d'une annulation opérateur (avant forceEndSync), pour que
    // pollJobUntilDone() (DeepLinkHandler) sache ne jamais déclarer ce
    // job "terminée avec succès", peu importe l'état du registre par
    // la suite.
    public void markJobCancelledByOperator(String jobId) {
        if (jobId == null || jobId.isEmpty()) return;
        ApiJob job;
        synchronized (apiJobs) { job = apiJobs.get(jobId); }
        if (job != null) job.cancelledByOperator = true;
    }

    // ---- Suivi "le registre a-t-il démarré après CMD_RUN ?" (21 oct 2026) ----
    private volatile String runJobIdSuivi = null;
    private volatile boolean runDemarrageVu = false;
    private volatile long runEnvoyeMs = 0L;

    /**
     * false UNIQUEMENT si ce contrôleur a envoyé CMD_RUN pour ce job et n'a jamais vu
     * « livraison active » depuis. Pour tout autre cas (autre job, contrôleur recréé,
     * reprise après coupure) renvoie true : comportement historique inchangé.
     */
    public boolean registreADemarreApresRun(String jobId) {
        if (jobId == null || jobId.isEmpty()) return true;
        String suivi = runJobIdSuivi;
        if (suivi == null || !suivi.equals(jobId)) return true;
        return runDemarrageVu;
    }

    public long msDepuisRun() {
        return runEnvoyeMs > 0 ? System.currentTimeMillis() - runEnvoyeMs : -1L;
    }

    public String resumeDernierTick() {
        LastTick lt = lastTick;
        if (lt == null) return "aucun tick";
        return String.format("ds=0x%04X dc=0x%04X net=%.1f gross=%.1f", lt.delStatus, lt.delCode, lt.net, lt.gross);
    }

    public boolean isJobCancelledByOperator(String jobId) {
        if (jobId == null || jobId.isEmpty()) return false;
        ApiJob job;
        synchronized (apiJobs) { job = apiJobs.get(jobId); }
        return job != null && job.cancelledByOperator;
    }

    public void forceRefreshTicketEtSaleNoPourJob(String jobId) {
        if (jobId == null || jobId.isEmpty()) return;
        ApiJob job;
        synchronized (apiJobs) { job = apiJobs.get(jobId); }
        if (job == null) return;
        try { job.ticketNo = readTicketNo23Uncached(); } catch (Exception ignored) {}
        try { job.saleNo = readSaleNo22(); } catch (Exception ignored) {}
        // ✅ AJOUTÉ (18 sept 2026, demande Paul — "encore ici 241 sur le
        // running_flowing... la fin de livraison est bonne") — trouvé un
        // TROISIÈME champ figé, distinct de ticketNo/saleNo (déjà
        // corrigés ci-dessus) : job.deliveryUid, construit UNE SEULE FOIS
        // à l'armement (numero_livraison + "-" + ticketNo, avec l'ancien
        // ticketNo périmé — ligne ~4226/4342) et jamais recalculé
        // ensuite, contrairement à ticketNo/saleNo. Reconstruit ici avec
        // la valeur de ticketNo tout juste rafraîchie, pour que ce
        // troisième champ reste cohérent avec les deux autres dans tout
        // snapshot ultérieur.
        if (job.numeroLivraison != null && !job.numeroLivraison.trim().isEmpty()
                && job.ticketNo != null && !job.ticketNo.trim().isEmpty()) {
            job.deliveryUid = job.numeroLivraison + "-" + job.ticketNo;
        }
    }

    private String readTicketNo23() throws Exception {
        // ✅ AJOUTÉ (12 août 2026, demande Paul — "oui pas utilisé
        // autrement") — court-circuite toute communication LCP si déjà
        // connu pour cette livraison. Voir cachedTicketNo23 (déclaration)
        // et son invalidation (api_deliveryOneShotStart, nouvelle
        // livraison) pour le vrai cycle de vie de ce cache.
        //
        // ✅ CORRIGÉ (27 août 2026, demande Paul — "régression sur le tick...
        // sale_number est 98, le ticket_number devrait lui aussi suivre...
        // le delivery-uid aussi devrait être 98") — TROUVÉ, confirmé avec
        // certitude : ce cache se fige à la PREMIÈRE lecture de la
        // livraison et ne se remet JAMAIS à jour tant qu'elle coule — par
        // conception (voir commentaire ci-dessus, 12 août). Ça tient pour
        // un VRAI ticket_number (censé rester fixe). Mais en mode repli
        // sale_number (ticket_number=0), la valeur mise en cache était le
        // sale_number du TOUT DÉBUT de la livraison — jamais réactualisée
        // si sale_number avance ensuite. dernierSaleNoConnu (utilisée pour
        // l'affichage "Sale Number"), lui, est TOUJOURS frais — d'où la
        // divergence entre les deux valeurs affichées. Corrigé : si la
        // valeur en cache est déjà identifiée comme un repli sale_number,
        // on ne la réutilise plus aveuglément — on revalide avec une
        // vraie relecture fraîche du #23 (elle-même peu coûteuse : un
        // seul champ, et retombe directement sur le même repli si #23 est
        // encore à 0).
        String cached = cachedTicketNo23;
        // ✅ CORRIGÉ (24 sept 2026, demande Paul — confirmé par log réel
        // avec horodatages, readTicketNo23Uncached() (vraie lecture
        // matérielle) se répétait environ chaque seconde pendant TOUTE
        // la durée de RUNNING_FLOWING, en concurrence directe avec le
        // vrai tick 200ms — violation de la règle du 28 août "zéro
        // lecture pendant RUNNING_FLOWING") — trouvé la vraie cause :
        // le correctif du 27 août (garder sale_number frais en repli)
        // désactivait le cache en PERMANENCE pour tout registre où le
        // repli sale_number est systématique (#23 toujours à 0,
        // impression non obligatoire — exactement ce registre). Le
        // cache est maintenant TOUJOURS utilisé pendant RUNNING_FLOWING,
        // peu importe le repli — la revalidation fraîche du 27 août ne
        // s'applique plus que HORS du flux actif, où elle ne peut plus
        // jamais entrer en contention avec le tick.
        if (cached != null && (state == DeliveryState.RUNNING_FLOWING || !dernierTicketEstSaleNumberFallback)) {
            return cached;
        }
        String result = readTicketNo23Uncached();
        cachedTicketNo23 = result;
        return result;
    }

    // ✅ AJOUTÉ (28 août 2026, demande Paul — "regarde les règles de ces
    // deux champs, il faut une table de transition") — RÈGLE OFFICIELLE
    // du fabricant (feuille de référence des champs LCR, colonne
    // Description), confirmée le 28 août — CONTRAIRE à l'hypothèse
    // discutée plus tôt dans la journée (on croyait sale_no ajusté à la
    // FIN et ticket_no au DÉBUT — c'est l'inverse) :
    //
    //   Field #22 SaleNumber  : "Sale number assigned to the current
    //     delivery. The sale number is incremented AT THE START of a
    //     delivery." → #22 est donc fiable DÈS LE DÉBUT d'une livraison.
    //
    //   Field #23 TicketNumber: "Ticket number to be printed on the next
    //     delivery ticket... The ticket number is incremented AFTER it is
    //     printed on a delivery ticket or duplicate delivery ticket."
    //     → #23 ne s'incrémente qu'APRÈS impression confirmée — jamais
    //     fiable avant la fin, et reste à 0 si aucun ticket n'est jamais
    //     réellement imprimé (ex: TicketRequired=2, "never print").
    //
    // Conséquence pratique : le repli sur SaleNumber(#22) ci-dessous
    // n'est PAS un pis-aller fragile mi-vol — #22 est, selon la doc,
    // déjà la valeur correcte de LA livraison en cours dès son
    // démarrage. C'est #23 (TicketNumber) qui ne se stabilise qu'à la
    // toute fin (impression), pas l'inverse.
    private String readTicketNo23Uncached() throws Exception {
        String tno = readU32FieldAsDecString(FIELD_TICKET_NUMBER);
        // ✅ ÉLARGI (20 août 2026, demande Paul — précisé en 3 cas) :
        // 1) ticket=0, sale≠0 → repli sur sale_number (identifiant valide)
        // 2) ticket=0, sale=0, TicketRequired≠2 → REGISTRE RÉINITIALISÉ
        //    (les deux compteurs à zéro en même temps, alors que
        //    l'impression est censée être active, n'est pas normal — ça
        //    indique un reset récent du registre). Ne JAMAIS retourner "0"
        //    dans ce cas — produirait un delivery_uid dégénéré du genre
        //    "...-0" en aval, inutile pour identifier la livraison. Repli
        //    sur un horodatage (secondes epoch) comme identifiant unique
        //    de repli, clairement journalisé pour rester traçable.
        // 3) ticket=0, sale=0, TicketRequired=2 → comportement du 11 août
        //    (jamais imprimer, ticket toujours à 0 par conception) — même
        //    protection anti-zéro appliquée ici aussi, par cohérence.
        if ("0".equals(tno)) {
            if (link instanceof Lc3Link) {
                android.util.Log.i("DeliveryController", "readTicketNo23: champ #23=0 sur LC3 — "
                    + "repli SaleNumber désactivé (numéros de champ LCR-II non confirmés pour LC3)");
                return tno;
            }
            try {
                String saleNo = readSaleNo22();
                if (!"0".equals(saleNo)) {
                    dernierTicketEstSaleNumberFallback = true; // ✅ AJOUTÉ (27 août 2026)
                    // ✅ CORRIGÉ (27 août 2026, demande Paul — "on doit être
                    // certain de voir si c'est sales_number vs ticket_number")
                    // — android.util.Log seul, invisible dans Support. La
                    // seule façon d'être certain quelle source a vraiment été
                    // utilisée. LogBus.api() ajouté, sans retirer le log
                    // existant.
                    try { com.pa.lcr.lcp.log.LogBus.apiUntilChanged(resolveLcpNode(), "TICKET-SOURCE", "[TICKET-SOURCE] Field #23 (ticket_number)=0 "
                            + "— repli sur SaleNumber #22=" + saleNo + " (la valeur finale utilisée EST le sale_number, "
                            + "pas le vrai ticket_number)"); } catch (Exception ignored) {}
                    android.util.Log.i("DeliveryController", "readTicketNo23: champ #23=0 "
                        + "— repli sur SaleNumber(#22)=" + saleNo);
                    return saleNo;
                }
                // Cas 2/3 — les deux compteurs sont à zéro.
                boolean ticketRequiredNeverPrint = false;
                try { ticketRequiredNeverPrint = isTicketRequiredNeverPrint(); } catch (Exception ignored) {}
                // ✅ CORRIGÉ (21 oct 2026, demande Paul — "on invente pas... l'heure à la place n'a jamais été
                // demandé") — AUCUN numéro inventé : ni heure, ni 0. Sale number illisible (ou à 0) = valeur
                // INCONNUE, retournée vide. L'appelant continue la livraison ; le vrai sale_number est relu à la fin.
                // (Preuve base 21 oct : tickets "1792586373"/"1792586535" = heure en secondes, lignes parasites
                // poussées à Dataverse pour les livraisons 358 et 359.)
                if (!ticketRequiredNeverPrint) {
                    android.util.Log.w("DeliveryController", "readTicketNo23: ticket=0 ET sale=0 avec "
                        + "TicketRequired≠2 — REGISTRE RÉINITIALISÉ probable. Aucun numéro inventé (valeur inconnue).");
                    try { com.pa.lcr.lcp.log.LogBus.err(resolveLcpNode(), "DeliveryController.readTicketNo23",
                            new Exception("Registre réinitialisé probable — ticket=0 et sale=0 simultanément")); } catch (Exception ignored) {}
                } else {
                    android.util.Log.w("DeliveryController", "readTicketNo23: ticket=0 et sale=0 "
                        + "(TicketRequired=2) — sale_number illisible à cet instant, aucun numéro inventé (valeur inconnue)");
                }
                try { com.pa.lcr.lcp.log.LogBus.api(resolveLcpNode(), "[TICKET-SOURCE] sale_number illisible (#22=0 et #23=0) — "
                        + "aucun numéro inventé, la valeur sera relue à la fin de la livraison"); } catch (Exception ignored) {}
                return "";
            } catch (Exception e) {
                // Lecture du sale_number en échec : valeur INCONNUE (pas "0", qui serait écrit comme un vrai ticket).
                android.util.Log.w("DeliveryController", "readTicketNo23: vérification du repli SaleNumber ERR: " + e.getMessage());
                try { com.pa.lcr.lcp.log.LogBus.err(resolveLcpNode(), "DeliveryController.readTicketNo23", e); } catch (Exception ignored) {}
                return "";
            }
        } else {
            dernierTicketEstSaleNumberFallback = false; // ✅ AJOUTÉ (27 août 2026) — vrai ticket direct, pas de repli
        }
        return tno;
    }
    // ✅ AJOUTÉ (28 août 2026) — Field #22 SaleNumber, doc fabricant :
    // incrémenté AU DÉBUT de la livraison — fiable dès le démarrage,
    // contrairement à #23 (TicketNumber) qui ne bouge qu'après impression.
    // Voir commentaire complet au-dessus de readTicketNo23Uncached().
    private String readSaleNo22() throws Exception {
        String r = readU32FieldAsDecString(FIELD_SALE_NUMBER);
        dernierSaleNoConnu = r; // ✅ AJOUTÉ (27 août 2026) — mis en cache pour affichage tab
        // ✅ CORRIGÉ (4 sept 2026, demande Paul — "pourquoi la connexion au
        // registre ne se fait plus automatiquement") — trouvé, confirmé :
        // ma première version appelait isTicketRequiredNeverPrint(), qui
        // peut déclencher un VRAI nouvel appel LCP (lcpGetField(37)) si le
        // cache est encore vide — un vrai deuxième verrou LCP, avec un
        // vrai timeout de 15s, silencieusement avalé par le try/catch —
        // exactement le genre de délai qui ralentit/bloque une vraie
        // séquence de connexion en cours, qui dispute probablement le même
        // verrou. Lit maintenant UNIQUEMENT le vrai cache déjà existant
        // (cachedTicketRequired) — jamais un nouvel appel LCP depuis ici.
        // Si le cache est encore vide, le drapeau sera mis à jour plus
        // tard, quand isTicketRequiredNeverPrint() sera vraiment appelée
        // ailleurs, dans un contexte déjà sûr.
        if (r != null && !r.trim().isEmpty() && !"0".equals(r.trim()) && cachedTicketRequired == 2) {
            dernierTicketEstSaleNumberFallback = true;
        }
        return r;
    }
    // ✅ AJOUTÉ (2 sept 2026, demande Paul — garde-fou pré-armement,
    // "running_flowing ne devrait jamais démarrer si j'ai pas le
    // sales_number") — trouvé (en validant mon propre correctif) que
    // api_readTicketNo23Frais() ne convient PAS pour ce garde-fou : elle
    // a déjà un repli horodatage intégré qui garantit une valeur non-vide
    // MÊME quand ticket=0 ET sale=0 simultanément (le cas exact que ce
    // garde-fou doit détecter) — masquant l'échec au lieu de le révéler.
    // Cette méthode expose la vraie lecture brute, sans repli, pour que
    // l'appelant puisse vraiment savoir si sale_number a échoué.
    public String api_readSaleNumberRaw() throws Exception {
        return readSaleNo22();
    }
    // ✅ AJOUTÉ (2 sept 2026, demande Paul — comprendre la règle métier
    // complète) — lecture BRUTE de ticket_number (#23), sans le repli
    // interne de readTicketNo23Uncached()/api_readTicketNo23Frais().
    // Nécessaire pour distinguer "vraiment imprimé" (valeur non-zéro) de
    // "toujours en cours, pas encore imprimé" (0) — le repli interne
    // masque cette distinction en retournant toujours quelque chose.
    public String api_readTicketNumberRaw() throws Exception {
        return readU32FieldAsDecString(FIELD_TICKET_NUMBER);
    }
    // ✅ AJOUTÉ (27 août 2026, demande Paul — "afficher le sales_number...
    // souligner lequel est utilisé") — dernière valeur connue, mise à jour
    // à chaque lecture réelle. Exposé pour que le tab puisse l'afficher
    // sans avoir à refaire sa propre lecture LCP séparée.
    public volatile String dernierSaleNoConnu = null;
    public String getDernierSaleNoConnu() { return dernierSaleNoConnu; }

    // =========================
    // Error handling / resync
    // =========================
    private void handleIoFailure(String ctx, Exception e) {
        if (listener != null) listener.onError(ctx, e);

// ✅ REPRO: erreur (sans TX/RX), best-effort
try {
    JSONObject d = new JSONObject();
    safeJsonPut(d, "ctx", ctx);
    safeJsonPut(d, "media", resolveActiveMedia());
    safeJsonPut(d, "transport_key", (link != null) ? link.getTransportKey() : JSONObject.NULL);
    tagErrorLevel(d, null, ctx, e);
    reproEvent(DeliveryLogStore.LEVEL_ERROR, "ERR_IO", "IO failure", d);
} catch (Exception ignored) {}

        String msg = (e != null && e.getMessage() != null) ? e.getMessage() : "";

        boolean hardFatal =
                msg.contains("Transport closed") ||
                msg.contains("Transport not open") ||
                msg.contains("Error writing") ||
                msg.contains("rc=-1") ||
                msg.contains("Connection closed");

        boolean retryish =
                msg.contains("Timeout waiting LCP response") ||
                msg.contains("Queued timeout");

        if ("requestLiveSample".equals(ctx)) return;

        if (hardFatal) { shutdown(true); return; }
        if (retryish && msg.contains("Queued timeout")) {
            // ✅ AJOUTÉ (21 déc 2026, demande Paul — « je veux être capable de faire une nouvelle livraison sans imprimante ») — export
            // Support 13:50:04–13:50:12 et 13:51:08 : 5 « Queued timeout last=0x26 » de suite déclaraient « Registre déconnecté » et
            // fermaient le lien alors que le registre répondait à chaque requête (0x26 = REQUEST_QUEUED = il est vivant, simplement
            // occupé avec son imprimante). Un registre occupé n'est pas un registre perdu : ces timeouts ne comptent plus vers la
            // déconnexion. Limite de sécurité : après 3 min SANS aucune réponse utile (lcpGetField remet busyDepuisMs à zéro), l'ancien
            // comportement reprend. Le silence complet (« Timeout waiting LCP response ») et les erreurs de transport comptent comme avant.
            long nowBusy = System.currentTimeMillis();
            if (busyDepuisMs == 0L) busyDepuisMs = nowBusy;
            if (nowBusy - busyDepuisMs < BUSY_MAX_AVANT_ESCALADE_MS) {
                consecutiveRetryishTimeouts = 0;
                if (nowBusy - dernierLogBusyMs > 30_000L) {
                    dernierLogBusyMs = nowBusy;
                    try { com.pa.lcr.lcp.log.LogBus.api(resolveLcpNode(), "[REGISTRE-OCCUPÉ] rc=0x26 depuis " + ((nowBusy - busyDepuisMs) / 1000)
                        + " s (" + ctx + ") — le registre répond, il est occupé : aucune déconnexion déclarée"); } catch (Exception ignoredLb) {}
                }
                return;
            }
        }
        if (retryish) {
            // ✅ FIX : escalade vers une vraie déconnexion après trop
            // d'échecs consécutifs — sinon softResync() se répète à l'infini
            // sur une déconnexion physique réelle, sans jamais notifier l'UI.
            // ✅ FIX (12 nov 2026, demande Paul — « le registre ne répond qu'aux commandes du cycle RUNNING_FLOWING ; en pause
            // je ne dois voir ni flamme ni message ») — preuve dans le code : ce compteur n'était JAMAIS remis à zéro après une
            // réponse réussie (seulement sur une erreur d'un autre type). Les timeouts de commandes HORS cycle (statut machine,
            // date/heure, relectures de champ…) s'additionnaient donc pendant toute la livraison : au 5e, au bout de minutes, on
            // déclarait une fausse déconnexion (DISCONNECTED → flamme « Communication perdue ») alors que le registre répondait
            // très bien au cycle net/gross. Maintenant : (1) les timeouts ne s'additionnent que dans une fenêtre de 15 s ;
            // (2) si le cycle live a répondu il y a moins de 5 s pendant une livraison, le registre est vivant : on ne déclare
            // pas de déconnexion, on resynchronise seulement.
            long nowRt = System.currentTimeMillis();
            boolean enLivraison = state == DeliveryState.RUNNING_FLOWING || state == DeliveryState.RUNNING_PAUSED;
            // Fenêtre de 15 s SEULEMENT pendant une livraison : hors livraison les lectures de statut (keep-alive jusqu'à 60 s)
            // doivent continuer à s'additionner pour déclarer une vraie déconnexion (comportement d'avant).
            if (enLivraison && nowRt - lastRetryishTimeoutMs > 15_000L) consecutiveRetryishTimeouts = 0;
            lastRetryishTimeoutMs = nowRt;
            consecutiveRetryishTimeouts++;
            android.util.Log.w("DeliveryController", "handleIoException [" + ctx + "]: retryish (\"" + msg
                    + "\"), consécutifs=" + consecutiveRetryishTimeouts + "/" + MAX_CONSECUTIVE_RETRYISH_TIMEOUTS);
            if (consecutiveRetryishTimeouts >= MAX_CONSECUTIVE_RETRYISH_TIMEOUTS) {
                long ageCycle = nowRt - lastCycleOkMs;
                boolean cycleVivant = enLivraison && lastCycleOkMs > 0L && ageCycle < 5_000L;
                if (cycleVivant) {
                    consecutiveRetryishTimeouts = 0;
                    try { com.pa.lcr.lcp.log.LogBus.api(resolveLcpNode(), "[TIMEOUT-HORS-CYCLE] " + MAX_CONSECUTIVE_RETRYISH_TIMEOUTS
                        + " timeouts (" + ctx + ") mais le cycle " + state + " répond (dernière lecture net/gross il y a " + ageCycle
                        + " ms) — registre vivant, aucune déconnexion déclarée"); } catch (Exception ignoredLb) {}
                    softResync("timeout/" + ctx);
                    return;
                }
                android.util.Log.w("DeliveryController", "handleIoException: seuil atteint — escalade vers shutdown(true) (vraie déconnexion)");
                consecutiveRetryishTimeouts = 0;
                shutdown(true);
                return;
            }
            softResync("timeout/" + ctx);
        } else {
            consecutiveRetryishTimeouts = 0;
        }
    }

    private void softResync(String reason) {
        if (isStopped()) return;
        long now = System.currentTimeMillis();
        if (now - lastResyncMs < 1500) return;
        lastResyncMs = now;

// ✅ REPRO: resync (sans IO additionnel)
try {
    JSONObject d = new JSONObject();
    safeJsonPut(d, "reason", reason);
    safeJsonPut(d, "media", resolveActiveMedia());
    safeJsonPut(d, "transport_key", (link != null) ? link.getTransportKey() : JSONObject.NULL);
    reproEvent(DeliveryLogStore.LEVEL_WARN, "SOFT_RESYNC", "Soft resync", d);
} catch (Exception ignored) {}

        link.drainInput(250);
        link.forceSyncNext(reason);
    }

    // =========================================================
    // ========================= API-Face =======================
    // =========================================================
    public ApiResult api_scanUsb() {
        if (link == null || link.isClosed()) {
            return ApiResult.fail("Scan USB: 0 - Aucun registre detecte.", "NO_DEVICE");
        }
        return ApiResult.ok("Scan USB: 1 - Registre detecte");
    }

    public ApiResult api_openPingUsb() {
        if (link == null || link.isClosed()) {
            return ApiResult.fail("Open/Ping USB: 0 - USB non pret.", "USB_NOT_READY");
        }
        return ApiResult.ok("Open/Ping USB: 1 - USB pret");
    }

    public ApiResult api_connectLcp() {
        if (link == null || link.isClosed()) {
            return ApiResult.fail("Connect LCP: 0 - USB non connecte.", "NO_TRANSPORT");
        }
        try {
            int[] ds = lcpDeliveryStatus();
            int delStatus = ds[0];
            int delCode = ds[1];

            boolean ticketPending = (delCode & DC_TICKET_PENDING) != 0;
            boolean flowActive = (delCode & DC_FLOW_ACTIVE) != 0;
            boolean deliveryActive = (delCode & DC_DELIVERY_ACTIVE) != 0;

            JSONObject data = new JSONObject();
            safeJsonPut(data, "deliveryActive", deliveryActive ? 1 : 0);
            safeJsonPut(data, "flowActive", flowActive ? 1 : 0);
            safeJsonPut(data, "ticketPending", ticketPending ? 1 : 0);

            // TickBus: publish ds/dc changes immediately
            try {
                LastTick prev = lastTick;
                double net = (prev != null) ? prev.net : 0.0;
                double gross = (prev != null) ? prev.gross : 0.0;
                publishTickIfChanged(net, gross, -1, -1, delStatus, delCode, state);
            } catch (Exception ignored) {}

            if (!deliveryActive && !ticketPending) {
                safeJsonPut(data, "next", "C");
                return ApiResult.ok("Connect LCP: 1 - CONNECTED pret a livrer (Faire C)", data);
            }
            safeJsonPut(data, "next", "A");
            return ApiResult.ok("Connect LCP: 1 - CONNECTED livraison en attente (Faire A)", data);

        } catch (Exception e) {
            JSONObject d = new JSONObject();
            safeJsonPut(d, "detail", (e.getMessage() != null) ? e.getMessage() : "");
            tagErrorLevel(d, "LCP", "api_connectLcp", e);
            return ApiResult.fail("Connect LCP: 0 - State check failed (0x28).", "STATE28_FAIL", d);
        }
    }

 // =========================================================
 // ✅ Ticket: Reprint current (API)
 // =========================================================
 /**
  * API: Reprint du ticket courant (PRINT_LAST_TICKET = 0x06).
  * Règle: interdit si ticketPending=1 -> FAIL code "TICKET_PENDING" (HTTP 422 côté ApiServer).
  */
 public ApiResult api_ticketReprintCurrent() {
        if (link == null || link.isClosed()) {
            return ApiResult.fail("Reprint: 0 - USB not ready.", "USB_NOT_READY");
        }
        try {
            // 0) Lire état ticketPending
            int[] ds = lcpDeliveryStatus();
            int delStatus = ds[0];
            int delCode = ds[1];
            boolean ticketPending = (delCode & DC_TICKET_PENDING) != 0;

            // 1) Lire serial_id registre (#80) = clé DB
            String serialId = null;
            try { serialId = decodeAzString(lcpGetField(FIELD_SERIAL_ID)); } catch (Exception ignored) {}

            // 2) Lookup DB: dernier RESULT pour ce serial_id (source de vérité)
            JSONObject resultObj = null;
            boolean resultFound = false;
            String ticketNoDb = null;
            DeliveryLogStore store = this.logStore;
            if (store != null && serialId != null && !serialId.trim().isEmpty()) {
                try {
                    DeliveryLogStore.LatestResultRow row = store.getLatestResultBySerial(serialId);
                    if (row != null && row.resultJson != null && !row.resultJson.trim().isEmpty()) {
                        ticketNoDb = row.ticketNo;
                        try {
                            resultObj = new JSONObject(row.resultJson);
                            resultFound = true;
                        } catch (Exception ignored) {
                            resultObj = null;
                            resultFound = false;
                        }
                    }
                } catch (Exception ignored) {
                }
            }

            // 3) Construire réponse
            JSONObject data = new JSONObject();
            safeJsonPut(data, "ticketPending", ticketPending ? 1 : 0);
            safeJsonPut(data, "delStatus", delStatus);
            safeJsonPut(data, "delCode", delCode);
            safeJsonPut(data, "serial_id", (serialId == null || serialId.trim().isEmpty()) ? JSONObject.NULL : serialId);

            // ticket_no = celui du RESULT DB (ou fallback row.ticketNo)
            String ticketNo = null;
            if (resultObj != null) ticketNo = resultObj.optString("ticket_no", null);
            if ((ticketNo == null || ticketNo.trim().isEmpty()) && ticketNoDb != null && !ticketNoDb.trim().isEmpty()) {
                ticketNo = ticketNoDb;
            }
            safeJsonPut(data, "ticket_no", (ticketNo == null || ticketNo.trim().isEmpty()) ? JSONObject.NULL : ticketNo);

            // delivery_uid depuis result_json si possible
            String deliveryUid = null;
            if (resultObj != null) deliveryUid = resultObj.optString("delivery_uid", null);
            safeJsonPut(data, "delivery_uid", (deliveryUid == null || deliveryUid.trim().isEmpty()) ? JSONObject.NULL : deliveryUid);

            safeJsonPut(data, "result_found", resultFound ? 1 : 0);
            safeJsonPut(data, "result", (resultObj == null) ? JSONObject.NULL : resultObj);

            // ✅ Option 2: string prête à persister côté Field Service
            safeJsonPut(data, "result_text", (resultObj == null) ? JSONObject.NULL : ("RESULT: " + resultObj.toString()));

            // 4) Gate: ticket pending -> demander Resolve (A)
            if (ticketPending) {
                safeJsonPut(data, "next", "A");
                return ApiResult.fail("Reprint: 0 - Ticket pending", "TICKET_PENDING", data);
            }

            // 5) Ticket DONE -> imprimer le dernier ticket (duplicate/last ticket)
            lcpIssueCommand(CMD_PRINT_LAST_TICKET);
            safeJsonPut(data, "action", "PRINT_LAST_TICKET_SENT");

            // 6) Si result absent, on ne bloque pas la commande; on indique simplement l'absence.
            if (!resultFound) {
                safeJsonPut(data, "result_note", "RESULT_NOT_FOUND_IN_DB");
            }

            return ApiResult.ok("Reprint: 1 - Print sent", data);

        } catch (Exception e) {
            JSONObject d = new JSONObject();
            safeJsonPut(d, "detail", safeMsg(e));
            tagErrorLevel(d, "LCP", "api_ticketReprintCurrent", e);
            return ApiResult.fail("Reprint: 0 - LCP error.", "REPRINT_FAIL", d);
        }
    }



    // =========================================================
    // ✅ Registre prêt / validateRegister
    // =========================================================
    public ApiResult api_registerValidate(
            String numero_livraison,
            Integer expected_lcrnode_dec,
            String expected_serial_id,
            Integer expected_product_number,
            String expected_compartment
    ) {
        return api_registerValidate(numero_livraison, expected_lcrnode_dec, expected_serial_id, expected_product_number, expected_compartment, true);
    }

public ApiResult api_registerValidate(
            String numero_livraison,
            Integer expected_lcrnode_dec,
            String expected_serial_id,
            Integer expected_product_number,
            String expected_compartment,
 boolean persist
    ){
        if (link == null || link.isClosed()) {
            return ApiResult.fail("Validate: 0 - USB not ready.", RegisterValidator.Codes.ERR_USB_PORT_NOT_READY);
        }

        // Vérification optionnelle du node attendu (si fourni)
        if (expected_lcrnode_dec != null) {
            try {
                int cur = link.getToAddr();
                if ((cur & 0xFF) != (expected_lcrnode_dec & 0xFF)) {
                    JSONObject d = new JSONObject();
                    safeJsonPut(d, "current_lcrnode_dec", cur & 0xFF);
                    safeJsonPut(d, "current_lcrnode_hex", String.format("0x%02X", cur & 0xFF));
                    safeJsonPut(d, "expected_lcrnode_dec", expected_lcrnode_dec & 0xFF);
                    safeJsonPut(d, "expected_lcrnode_hex", String.format("0x%02X", expected_lcrnode_dec & 0xFF));
                    return ApiResult.fail("Validate: 0 - LCR node mismatch", RegisterValidator.Codes.ERR_LCP_CONNECT_FAILED, d);
                }
            } catch (Exception ignored) {}
        }

        try {
            FullStatus fs = readFullStatus("VALIDATE/full");

            // keep last known dev/prn for B+ tick bus
            lastDevStatusKnown = fs.devStatus;
            lastPrnStatusKnown = fs.prnStatus;

            // Identifiants registre
            String ticketNo = readTicketNo23();
            String saleNo = readSaleNo22();
            String serialId = decodeAzString(lcpGetField(FIELD_SERIAL_ID));

            // Produit actif (si lisible)
            Integer activeProduct1to16 = null;
            try {
                byte[] p = lcpGetField(FIELD_ACTIVE_PRODUCT);
                if (p != null && p.length >= 1) {
                    activeProduct1to16 = (p[0] & 0xFF) + 1;
                }
            } catch (Exception ignored) {}

            // ✅ AJOUTÉ (24 août 2026, demande Paul — "si on peut ajouter le
            // type de produit et la description et le code produit ce
            // serait parfait") — pour le repli "BD vierge" (recovery depuis
            // lastResultJson quand register_products est vide). Field #0
            // (ci-dessus) pointe déjà sur le produit actif — lire #11/#1/#94
            // ICI lit ce MÊME produit, pas un scan des 16 slots — rapide,
            // 3 lectures au lieu de 48. Exposé dans le JSON pour que ça
            // voyage jusqu'à lastResultJson.payload et survive même si
            // register_products est vidé/jamais peuplé.
            String activeProductDescription = null, activeProductCode = null;
            Integer activeProductType = null;
            try {
                byte[] f11 = lcpGetField(11);
                if (f11 != null && f11.length > 0)
                    activeProductDescription = new String(f11, java.nio.charset.StandardCharsets.US_ASCII)
                            .replace("\0", "").trim();
            } catch (Exception ignored) {}
            try {
                byte[] f1 = lcpGetField(1);
                if (f1 != null && f1.length > 0)
                    activeProductCode = new String(f1, java.nio.charset.StandardCharsets.US_ASCII)
                            .replace("\0", "").trim();
            } catch (Exception ignored) {}
            try {
                byte[] f94 = lcpGetField(94);
                if (f94 != null && f94.length > 0) activeProductType = f94[0] & 0xFF;
            } catch (Exception ignored) {}

            // ✅ AJOUTÉ (20 août 2026, demande Paul — "récupérer le produit
            // et le preset si on trouve le ticket_number ou sale_number")
            // — le produit était déjà lu ici, jamais le preset. Ajouté aux
            // côtés du produit, même appel, même échelle (cachedDigits)
            // que readNetGrossL()/writePresetNet_WithCacheOrFallback()
            // ailleurs dans ce fichier — corrélé avec ticketNo/saleNo déjà
            // résolus ci-dessus (incluant le fix anti-"0" d'aujourd'hui).
            Double presetGrossL = null, presetNetL = null;
            try {
                ensureDigits();
                double scalePreset = Math.pow(10, cachedDigits);
                byte[] pg = lcpGetField(5); // GrossPreset_PL
                if (pg != null) presetGrossL = (beI32(pg) & 0xFFFFFFFFL) / scalePreset;
                byte[] pn = lcpGetField(FIELD_PRESET_NET); // #6, NetPreset_PL
                if (pn != null) presetNetL = (beI32(pn) & 0xFFFFFFFFL) / scalePreset;
            } catch (Exception ignored) {
                // Lecture best-effort — ne bloque jamais le reste de la validation.
            }

            // delivery_uid (peut être null)
            String deliveryUid = null;
            if (numero_livraison != null && !numero_livraison.trim().isEmpty()
                    && ticketNo != null && !ticketNo.trim().isEmpty()) {
                deliveryUid = numero_livraison + "-" + ticketNo;
            }

            // Validations
            boolean serialMatch = true;
            if (expected_serial_id != null && !expected_serial_id.trim().isEmpty()) {
                serialMatch = expected_serial_id.trim().equalsIgnoreCase(serialId);
            }

            boolean productOk = true;
            if (expected_product_number != null && activeProduct1to16 != null) {
                productOk = expected_product_number.intValue() == activeProduct1to16.intValue();
            }

            boolean compartmentOk = true;
            if (expected_compartment != null) {
                // Non lisible sur LCP ici: validation présence
                compartmentOk = !expected_compartment.trim().isEmpty();
            }

            JSONObject data = new JSONObject();
            safeJsonPut(data, "numero_livraison", numero_livraison == null ? JSONObject.NULL : numero_livraison);
            safeJsonPut(data, "lcrnode_dec", link.getToAddr() & 0xFF);
            safeJsonPut(data, "lcrnode_hex", String.format("0x%02X", link.getToAddr() & 0xFF));
            safeJsonPut(data, "from_dec", link.getHostAddr() & 0xFF);
            safeJsonPut(data, "from_hex", String.format("0x%02X", link.getHostAddr() & 0xFF));
            safeJsonPut(data, "deliveryActive", fs.deliveryActive ? 1 : 0);
            safeJsonPut(data, "flowActive", fs.flowActive ? 1 : 0);
            safeJsonPut(data, "ticketPending", fs.ticketPending ? 1 : 0);
            safeJsonPut(data, "ticket_no", ticketNo);
            safeJsonPut(data, "sale_no", saleNo);
            safeJsonPut(data, "serial_id", serialId);
            safeJsonPut(data, "delivery_uid", deliveryUid == null ? JSONObject.NULL : deliveryUid);
            safeJsonPut(data, "active_product", activeProduct1to16 == null ? JSONObject.NULL : activeProduct1to16);
            // ✅ AJOUTÉ (24 août 2026) — voir commentaire à la lecture, plus haut.
            safeJsonPut(data, "active_product_description", activeProductDescription == null ? JSONObject.NULL : activeProductDescription);
            safeJsonPut(data, "active_product_code", activeProductCode == null ? JSONObject.NULL : activeProductCode);
            safeJsonPut(data, "active_product_type", activeProductType == null ? JSONObject.NULL : activeProductType);
            // ✅ AJOUTÉ (20 août 2026) — voir commentaire à la lecture, plus haut.
            safeJsonPut(data, "preset_gross_l", presetGrossL == null ? JSONObject.NULL : presetGrossL);
            safeJsonPut(data, "preset_net_l", presetNetL == null ? JSONObject.NULL : presetNetL);
            safeJsonPut(data, "expected_product_number", expected_product_number == null ? JSONObject.NULL : expected_product_number);
            safeJsonPut(data, "expected_compartment", expected_compartment == null ? JSONObject.NULL : expected_compartment);
            safeJsonPut(data, "serial_match", serialMatch ? 1 : 0);
            safeJsonPut(data, "product_ok", productOk ? 1 : 0);
            safeJsonPut(data, "compartment_ok", compartmentOk ? 1 : 0);

            // READY = toutes conditions OK + pas ticket pending + pas delivery active
            boolean ready = (!fs.ticketPending && !fs.deliveryActive && serialMatch && productOk && compartmentOk);
            safeJsonPut(data, "ready", ready ? 1 : 0);

            // ✅ TickBus: publish ds/dc/dev/prn/state changes quickly
            try {
                LastTick prev = lastTick;
                double net = (prev != null) ? prev.net : 0.0;
                double gross = (prev != null) ? prev.gross : 0.0;
                publishTickIfChanged(net, gross, fs.devStatus, fs.prnStatus, fs.delStatus, fs.delCode, state);
            } catch (Exception ignored) {}

            // UI callback
            try {
                if (listener != null) listener.onTicketInfo(ticketNo, deliveryUid);
            } catch (Exception ignored) {}

            // SQLite logs (best-effort)
            DeliveryLogStore store = this.logStore;
            if (persist && store != null && serialId != null && !serialId.isEmpty()
                    && ticketNo != null && !ticketNo.isEmpty()) {

                String stateTxt = ready ? "VALIDATE_READY" : "VALIDATE_BLOCKED";
                if (fs.ticketPending) stateTxt = "TICKET_PENDING";
                else if (fs.deliveryActive) stateTxt = "DELIVERY_ACTIVE";
                else if (!serialMatch) stateTxt = "SERIAL_MISMATCH";
                else if (!productOk) stateTxt = "PRODUCT_MISMATCH";
                else if (!compartmentOk) stateTxt = "COMPARTMENT_MISMATCH";

                store.upsertSummaryAsync(serialId, ticketNo, saleNo, stateTxt, DeliveryLogStore.SOURCE_API, null,
                        data.toString(), null);

                store.openAttemptAsync(serialId, ticketNo, DeliveryLogStore.SOURCE_API, null, attemptId -> {
                    store.addEventAsync(attemptId, DeliveryLogStore.LEVEL_INFO, "REGISTER_VALIDATE",
                            "Validate register", data.toString());
                    store.closeAttemptAsync(attemptId, ready ? "READY" : "BLOCKED", data.toString(), null);
                });
            }

            // Décisions bloquantes
            if (fs.ticketPending) {
                return ApiResult.fail("Validate: 0 - Ticket pending.", RegisterValidator.Codes.ERR_TICKET_PENDING, data);
            }
            if (fs.deliveryActive) {
                return ApiResult.fail("Validate: 0 - Delivery active.", RegisterValidator.Codes.ERR_DELIVERY_ACTIVE, data);
            }
            if (!serialMatch) {
                return ApiResult.fail("Validate: 0 - Serial mismatch.", RegisterValidator.Codes.ERR_SERIAL_ID_MISMATCH, data);
            }
            if (!productOk) {
                return ApiResult.fail("Validate: 0 - Product mismatch.", RegisterValidator.Codes.ERR_PRODUCT_MISMATCH, data);
            }
            if (!compartmentOk) {
                return ApiResult.fail("Validate: 0 - Compartment mismatch.", RegisterValidator.Codes.ERR_COMPARTMENT_MISMATCH, data);
            }

            return ApiResult.ok("Validate: 1 - READY", data);

        } catch (Exception e) {
            JSONObject d = new JSONObject();
            safeJsonPut(d, "detail", safeMsg(e));
            tagErrorLevel(d, "LCP", "api_registerValidate", e);
            return ApiResult.fail("Validate: 0 - LCP error.", RegisterValidator.Codes.ERR_LCP_CONNECT_FAILED, d);
        }
    }

    public ApiResult api_deliveryAlignA() {
        if (link == null || link.isClosed()) {
            return ApiResult.fail("Align A: 0 - USB non pret.", "USB_NOT_READY");
        }
        try {
            // ✅ (4 août 2026, demande Paul) — Align/Recover ("Resolve") est le
            // mécanisme de récupération d'un registre en état zombie : il doit
            // s'exécuter peu importe l'état, c'est voulu, pas un bug. En usage
            // normal, ce cas zombie se manifeste par ticket_pending (pas
            // nécessairement deliveryActive). On capture donc d'abord un
            // instantané complet (net/gross/ticket/état) AVANT
            // doAlignOrRecoverFull() dès que ticket_pending et/ou deliveryActive
            // est détecté, pour pouvoir rattraper la BD après coup si le recover
            // finalise/efface un ticket que l'app n'avait pas encore capturé.
            // Best-effort — même philosophie que LocalDeliveryBackup/ApiTraceStore
            // — ne bloque jamais l'opération elle-même en cas d'échec de sauvegarde.
            try {
                int[] dsPre = lcpDeliveryStatus();
                int delCodePre = dsPre[1];
                boolean deliveryActivePre = (delCodePre & DC_DELIVERY_ACTIVE) != 0;
                boolean ticketPendingPre  = (delCodePre & DC_TICKET_PENDING) != 0;
                // ✅ FIX (4 août 2026) — le cas normal d'usage de Resolve est
                // ticket_pending (pas nécessairement deliveryActive). Élargi pour
                // couvrir les deux — sinon le cas le plus fréquent (ticket pending
                // zombie) n'était jamais capturé.
                if (deliveryActivePre || ticketPendingPre) {
                    double[] ngPre = readNetGrossL();
                    String ticketNoPre = readTicketNo23();
                    String saleNoPre = readSaleNo22();
                    String serialIdPre = decodeAzString(lcpGetField(FIELD_SERIAL_ID));
                    JSONObject snap = new JSONObject();
                    safeJsonPut(snap, "reason", "PRE_ALIGN_RECOVER_ZOMBIE_SNAPSHOT");
                    safeJsonPut(snap, "net_l", ngPre[0]);
                    safeJsonPut(snap, "gross_l", ngPre[1]);
                    safeJsonPut(snap, "ticket_no", ticketNoPre);
                    safeJsonPut(snap, "sale_no", saleNoPre);
                    safeJsonPut(snap, "serial_id", serialIdPre);
                    safeJsonPut(snap, "delCode", delCodePre);
                    safeJsonPut(snap, "deliveryActive_before", deliveryActivePre ? 1 : 0);
                    safeJsonPut(snap, "ticketPending_before", ticketPendingPre ? 1 : 0);
                    safeJsonPut(snap, "state_before", state.name());
                    safeJsonPut(snap, "ts_ms", System.currentTimeMillis());

                    DeliveryLogStore storePre = this.logStore;
                    if (storePre != null && serialIdPre != null && !serialIdPre.isEmpty()
                            && ticketNoPre != null && !ticketNoPre.isEmpty()) {
                        storePre.upsertSummaryAsync(serialIdPre, ticketNoPre, saleNoPre,
                            "PRE_ALIGN_RECOVER", DeliveryLogStore.SOURCE_API, null, snap.toString(), null);
                        storePre.openAttemptAsync(serialIdPre, ticketNoPre, DeliveryLogStore.SOURCE_API, null, attemptId -> {
                            try {
                                storePre.addEventAsync(attemptId, DeliveryLogStore.LEVEL_WARN,
                                    "PRE_ALIGN_RECOVER_SNAPSHOT",
                                    "Sauvegarde avant Align/Recover — ticket pending et/ou livraison active détecté",
                                    snap.toString());
                                storePre.closeAttemptAsync(attemptId, "SNAPSHOT", snap.toString(), null);
                            } catch (Exception ignored) {}
                        });
                    }
                    emitLog("[ALIGN-A] ⚠ Instantané pré-recover capturé — ticket=" + ticketNoPre
                        + " net=" + ngPre[0] + " gross=" + ngPre[1]
                        + " (ticketPending=" + ticketPendingPre + " deliveryActive=" + deliveryActivePre + ")");
                }
            } catch (Exception e) {
                emitLog("[ALIGN-A] pré-snapshot ERR (non bloquant): " + e.getMessage());
            }

            doAlignOrRecoverFull();
            int[] ds = lcpDeliveryStatus();
            int delStatus = ds[0];
            int delCode = ds[1];

            boolean ticketPending = (delCode & DC_TICKET_PENDING) != 0;
            boolean flowActive = (delCode & DC_FLOW_ACTIVE) != 0;
            boolean deliveryActive = (delCode & DC_DELIVERY_ACTIVE) != 0;

            JSONObject data = new JSONObject();
            safeJsonPut(data, "deliveryActive", deliveryActive ? 1 : 0);
            safeJsonPut(data, "flowActive", flowActive ? 1 : 0);
            safeJsonPut(data, "ticketPending", ticketPending ? 1 : 0);
            safeJsonPut(data, "next", (!deliveryActive && !ticketPending) ? "C" : "A");
            safeJsonPut(data, "state", state.name());
            safeJsonPut(data, "live_status", (!deliveryActive && !ticketPending)
                    ? "LIVE: CONNECTED - Ready"
                    : (ticketPending ? "LIVE: CONNECTED - Ticket pending" : "LIVE: CONNECTED - Delivery/Flow active"));

            // TickBus publish ds/dc change (net/gross unchanged)
            try {
                LastTick prev = lastTick;
                double net = (prev != null) ? prev.net : 0.0;
                double gross = (prev != null) ? prev.gross : 0.0;
                publishTickIfChanged(net, gross, -1, -1, delStatus, delCode, state);
            } catch (Exception ignored) {}

            return ApiResult.ok("Align A: 1 - Align/Recover executed", data);

        } catch (Exception e) {
            JSONObject d = new JSONObject();
            safeJsonPut(d, "detail", (e.getMessage() != null) ? e.getMessage() : "");
            tagErrorLevel(d, "LCP", "api_deliveryAlignA", e);
            return ApiResult.fail("Align A: 0 - Failed", "ALIGN_FAIL", d);
        }
    }

    public ApiResult api_deliveryStartC(int product1to16, double presetNet) {
        if (link == null || link.isClosed()) {
            return ApiResult.fail("Delivery StartC: 0 - USB not ready.", "USB_NOT_READY");
        }
        try {
            int[] ds0 = lcpDeliveryStatus();
            int delStatus0 = ds0[0];
            int delCode0 = ds0[1];

            boolean ticketPending0 = (delCode0 & DC_TICKET_PENDING) != 0;
            boolean flowActive0 = (delCode0 & DC_FLOW_ACTIVE) != 0;
            boolean deliveryActive0 = (delCode0 & DC_DELIVERY_ACTIVE) != 0;

            JSONObject data = new JSONObject();
            safeJsonPut(data, "product", product1to16);
            safeJsonPut(data, "preset_net", presetNet);
            safeJsonPut(data, "deliveryActive", deliveryActive0 ? 1 : 0);
            safeJsonPut(data, "flowActive", flowActive0 ? 1 : 0);
            safeJsonPut(data, "ticketPending", ticketPending0 ? 1 : 0);

            // TickBus publish ds/dc change (net/gross unchanged)
            try {
                LastTick prev = lastTick;
                double net = (prev != null) ? prev.net : 0.0;
                double gross = (prev != null) ? prev.gross : 0.0;
                publishTickIfChanged(net, gross, -1, -1, delStatus0, delCode0, state);
            } catch (Exception ignored) {}

            if (deliveryActive0 || ticketPending0 || flowActive0) {
                safeJsonPut(data, "next", "A");
                return ApiResult.ok("Delivery StartC: 1 - Not ready for C (use A)", data);
            }

            // ✅ Générer jobId UUID comme OneShot
            String jobId = java.util.UUID.randomUUID().toString();
            ApiJob job = new ApiJob(jobId);
            job.productNumber    = product1to16;
            job.presetNetL_requested = presetNet;
            job.presetNetL_applied   = presetNet;
            job.startMs          = System.currentTimeMillis();
            job.media            = "bt";
            synchronized (apiJobs) { apiJobs.put(jobId, job); }
            lastActiveJobId = jobId;
            
            startDelivery(product1to16, presetNet);
            safeJsonPut(data, "jobId",        jobId);
            String tno = "";
            try { tno = readTicketNo23(); } catch (Exception ignored) {}
            safeJsonPut(data, "delivery_uid", "-" + (tno.isEmpty() ? "?" : tno));
            safeJsonPut(data, "ticket_no",    tno.isEmpty() ? JSONObject.NULL : tno);
            safeJsonPut(data, "media",        "bt");
            safeJsonPut(data, "state",        "CONNECTED");
            safeJsonPut(data, "next",         "POLL");
            return ApiResult.ok("Delivery StartC: 1 - Start requested", data);

        } catch (Exception e) {
            JSONObject d = new JSONObject();
            safeJsonPut(d, "detail", (e.getMessage() != null) ? e.getMessage() : "");
            tagErrorLevel(d, "LCP", "api_deliveryStartC", e);
            return ApiResult.fail("Delivery StartC: 0 - orchestration error", "STARTC_FAIL", d);
        }
    }

    private JSONArray actionsContinueTerminate() {
        JSONArray a = new JSONArray();
        a.put("CONTINUER");
        a.put("TERMINER");
        return a;
    }

    private String liveStatusArmed() {
        // ✅ CORRIGÉ (28 août 2026, demande Paul) — cohérent avec
        // setState(RUNNING_FLOWING) dans api_deliveryOneShotStart() —
        // le texte disait "CONNECTED" alors que l'état réel devient
        // maintenant RUNNING_FLOWING dès l'armement.
        return "LIVE: RUNNING_FLOWING - ARMED (en attente CONTINUER)";
    }

    /**
     * Diagnostic reset — remet les compteurs net/gross à zéro si négatifs.
     *
     * Appelable depuis :
     *   - api_deliveryOneShotStart() (automatique si net/gross < 0)
     *   - UI entretien (manuel)
     *   - UI admin (bouton diagnostic)
     *
     * LCR-II : opDiagnosticReset() → Auxiliary(0x03) + Print(0x06) + poll
     * LC3    : NO-OP (à implémenter quand spec LC3 disponible)
     *
     * Colonnes Dataverse à ajouter (TODO):
     *   lcr_pre_delivery_net, lcr_pre_delivery_gross, lcr_diagnostic_reset
     */
    /** Lecture brute net/gross (L) — réutilisée par api_diagnosticReset() et le
     *  check post-activation RUNNING_FLOWING. Ne fait aucune action, lecture seule. */
    // ✅ Cooldown pour éviter de redéclencher la correction à chaque poll tant que
    // le bit 0x0040 reste actif le temps que la correction se termine.
    private volatile long lastPulserReversalCorrectionMs = 0;
    private static final long PULSER_REVERSAL_COOLDOWN_MS = 15_000;

    /**
     * Delivery Status bit 0x0040 détecté ("current delivery WAS TERMINATED due to
     * too many pulser reversals" — retour d'air). Le mot-clé est "was terminated" :
     * le registre a DÉJÀ arrêté la livraison lui-même, automatiquement — on ne
     * force plus rien (pas de forceEndSync/CMD_END, qui risquerait d'imprimer un
     * ticket dupliqué pour une livraison déjà terminée côté registre). On se
     * contente de valider le retour (api_diagnosticReset confirme/remet net/gross
     * à zéro) puis de repartir la livraison sur le même job/ticket via CMD_RUN.
     */
    private void checkPulserReversalAndCorrect() {
        long now = System.currentTimeMillis();
        if (now - lastPulserReversalCorrectionMs < PULSER_REVERSAL_COOLDOWN_MS) return;
        lastPulserReversalCorrectionMs = now;

        emitLog("[PULSER-REVERSAL] bit 0x0040 détecté (livraison déjà terminée par le registre)"
            + " — validation du retour et reprise en cours");

        try {
            // ✅ Capturer le volume de CE segment AVANT le reset — seulement s'il
            // est positif (une lecture négative ne représente jamais du volume
            // réellement livré, c'est précisément la valeur cassée qu'on corrige).
            // Additionné au cumul logiciel pour ne jamais perdre ce qui a été
            // livré dans les segments précédents, peu importe combien de fois
            // le gun est réactivé pendant cette même livraison.
            try {
                double[] segment = readNetGrossL();
                if (segment[0] > 0) cumulativeCorrectedNetL   += segment[0];
                if (segment[1] > 0) cumulativeCorrectedGrossL += segment[1];
                emitLog("[PULSER-REVERSAL] segment capturé net=" + segment[0] + " gross=" + segment[1]
                    + " — cumul total net=" + cumulativeCorrectedNetL + " gross=" + cumulativeCorrectedGrossL);
            } catch (Exception e) {
                emitLog("[PULSER-REVERSAL] lecture segment ERR (non bloquant): " + e.getMessage());
            }
            pulserResetCount++;

            ApiResult reset = api_diagnosticReset();
            boolean resetOk = reset != null && reset.data != null
                && reset.data.optBoolean("reset_done", false);
            emitLog("[PULSER-REVERSAL] validation retour " + (resetOk ? "OK (net/gross confirmés)" : "pas nécessaire/échec")
                + " — renvoi CMD_RUN pour reprise à 0 (activation #" + pulserResetCount + ")");

            lcpIssueCommand(CMD_RUN);
            continueGraceUntilMs = System.currentTimeMillis() + CONTINUE_GRACE_MS;
            setState(DeliveryState.RUNNING_FLOWING);

            emitLog("[PULSER-REVERSAL] reprise à 0 effectuée");
        } catch (Exception e) {
            emitLog("[PULSER-REVERSAL] correction ERR: " + e.getMessage());
        }
    }

    private double[] readNetGrossL() throws Exception {
        byte[] netRaw   = lcpGetField(45); // FIELD_NET_COUNT
        byte[] grossRaw = lcpGetField(44); // FIELD_GROSS_COUNT
        int netRaw32    = toInt32(netRaw);
        int grossRaw32  = toInt32(grossRaw);
        // ✅ FIX : utiliser le MÊME cachedDigits/ensureDigits() que tout le reste
        // du fichier (writePresetNet, api_deliveryOneShotStart, api_deliveryJobGet,
        // etc.) au lieu d'une lecture indépendante de Field #39 ici. Deux lectures
        // séparées pouvaient diverger (timing différent) et produire une échelle
        // différente d'un endroit à l'autre — exactement le genre d'écart qui
        // donnait 15.5 au registre vs 1.55 dans l'app (facteur 10, une décimale
        // en trop).
        ensureDigits();
        double scale = Math.pow(10, cachedDigits);
        double netL   = netRaw32 / scale;
        double grossL = grossRaw32 / scale;
        // ✅ Garde-fou : une valeur absurde (lecture corrompue, glitch de
        // communication) ne doit jamais s'accumuler dans le cumul logiciel ni
        // déclencher une correction. Un vrai retour d'air reste modeste
        // (quelques litres) — au-delà d'un seuil très large, c'est une donnée
        // à ignorer, pas une valeur réelle.
        if (Math.abs(netL) > 100_000.0)   netL   = 0.0;
        if (Math.abs(grossL) > 100_000.0) grossL = 0.0;
        return new double[]{ netL, grossL };
    }

    public ApiResult api_diagnosticReset() {
        JSONObject d = new JSONObject();
        try {
            double[] ng = readNetGrossL();
            double netL = ng[0], grossL = ng[1];
            boolean negative = netL < 0 || grossL < 0;

            safeJsonPut(d, "net_before_l",   netL);
            safeJsonPut(d, "gross_before_l", grossL);
            safeJsonPut(d, "reset_done",     false);

            if (!negative) {
                // Pas de reset nécessaire
                safeJsonPut(d, "msg", "net/gross OK — pas de reset nécessaire");
                return ApiResult.ok("Diagnostic: pas de reset nécessaire", d);
            }

            emitLog("[DIAGNOSTIC] net=" + netL + " gross=" + grossL
                + " négatif — reset en cours...");

            // Envoyer séquence reset via link
            withLcpLockVoid(() -> {
                link.opDiagnosticReset(10000);
                return null;
            });

            safeJsonPut(d, "reset_done", true);
            safeJsonPut(d, "msg", "Reset effectué — net_avant=" + netL + " gross_avant=" + grossL);
            emitLog("[DIAGNOSTIC] Reset OK");

            // ✅ Notifier la couche UI (qui a accès au Context) pour persister un
            // enregistrement d'audit et le mettre en file pour sync Dataverse.
            try {
                if (listener != null) {
                    listener.onDiagnosticReset(
                        lastNumeroLivraison != null ? lastNumeroLivraison : "",
                        netL, grossL);
                }
            } catch (Exception ignored) {}

            return ApiResult.ok("Diagnostic reset OK", d);

        } catch (Exception e) {
            safeJsonPut(d, "error", e.getMessage());
            emitLog("[DIAGNOSTIC] ERR: " + e.getMessage());
            return ApiResult.fail("Diagnostic reset ERR: " + e.getMessage(), "DIAGNOSTIC_ERR", d);
        }
    }

    /** Convertit bytes big-endian signé en int */
    private static int toInt32(byte[] b) {
        if (b == null || b.length < 4) return 0;
        return ((b[0] & 0xFF) << 24) | ((b[1] & 0xFF) << 16)
             | ((b[2] & 0xFF) << 8)  |  (b[3] & 0xFF);
    }

    // 🔜 AMÉLIORATION FUTURE (13 août 2026, discutée avec Paul — séquence
    // d'initialisation en 6 sections dans RegisterTabFragment) — product1to16
    // et presetNetL viennent actuellement de 4 appelants différents
    // (3 dans DeepLinkHandler.java, 1 dans RegisterTabFragment.lancerDepuisStore),
    // chacun dérivant ces valeurs à sa façon. RegisterTabFragment valide
    // maintenant produit + preset dès la section 2 de sa séquence d'init
    // (initValidatedProductIdx / initValidatedPresetL, voir runInitSequence())
    // — mais rien ne branche encore CES valeurs validées vers les 3 appels
    // dans DeepLinkHandler.java. Pas bloquant : cette méthode écrit déjà
    // produit et preset ENSEMBLE, au bon moment (à l'armement, pas avant) —
    // exactement le comportement voulu. Reste à faire : passer
    // initValidatedProductIdx+1/initValidatedPresetL depuis RegisterTabFragment
    // à travers DeepLinkHandler.lancerLivraison() jusqu'ici, pour que
    // l'armement utilise les valeurs déjà validées par la séquence plutôt que
    // de les re-dériver à ce moment précis. Nécessite d'examiner les 3 sites
    // d'appel dans DeepLinkHandler.java un par un — pas fait aujourd'hui pour
    // éviter de casser le chemin déjà fonctionnel du deep link réel sans test.
    public ApiResult api_deliveryOneShotStart(String numero_livraison, int product1to16, double presetNetL, String compartment) {
        if (link == null || link.isClosed()) {
            return ApiResult.fail("Delivery OneShot: 0 - USB not ready.", "USB_NOT_READY");
        }

        // ✅ FIX (4 août 2026, demande Paul : "ne jamais courcircuiter le processus
        // en cours") — vérifier deliveryActive AVANT tout effet de bord. Avant ce
        // fix, api_diagnosticReset() (qui peut envoyer un VRAI reset matériel
        // link.opDiagnosticReset() si net/gross lit négatif) et la remise à zéro
        // de cumulativeCorrectedNetL/GrossL/pulserResetCount s'exécutaient
        // INCONDITIONNELLEMENT, avant même de savoir si une livraison était déjà
        // en cours. Un appel API dupliqué (ou un double-clic UI) pendant une
        // livraison RUNNING_FLOWING pouvait donc déclencher un reset matériel en
        // plein milieu du flux physique (net/gross négatif transitoire = exactement
        // le symptôme normal d'un pulser-reversal en cours) et effacer l'historique
        // de correction pulser-reversal de la livraison active — même si l'appel
        // lui-même était ensuite correctement refusé plus bas ("already active").
        // Maintenant : lecture readonly du statut d'abord, bail-out immédiat et
        // sans aucun effet de bord si une livraison tourne déjà.
        try {
            int[] dsEarly = lcpDeliveryStatus();
            int delCodeEarly = dsEarly[1];
            if ((delCodeEarly & DC_DELIVERY_ACTIVE) != 0) {
                String ticketNoEarly = readTicketNo23();
                String saleNoEarly = readSaleNo22();
                String serialIdEarly = decodeAzString(lcpGetField(FIELD_SERIAL_ID));
                boolean ticketPendingEarly = (delCodeEarly & DC_TICKET_PENDING) != 0;
                String deliveryUidEarly = (numero_livraison == null ? "" : numero_livraison) + "-" + (ticketNoEarly == null || ticketNoEarly.isEmpty() ? "?" : ticketNoEarly);
                JSONObject data = new JSONObject();
                safeJsonPut(data, "numero_livraison", numero_livraison);
                safeJsonPut(data, "ticket_no", ticketNoEarly);
                safeJsonPut(data, "sale_no", saleNoEarly);
                safeJsonPut(data, "serial_id", serialIdEarly);
                safeJsonPut(data, "delivery_uid", deliveryUidEarly);
                safeJsonPut(data, "deliveryActive", 1);
                safeJsonPut(data, "ticketPending", ticketPendingEarly ? 1 : 0);
                safeJsonPut(data, "armed", 0);
                safeJsonPut(data, "state", state.name());
                safeJsonPut(data, "live_status", "LIVE: Delivery already active");
                safeJsonPut(data, "available_actions", actionsContinueTerminate());
                return ApiResult.ok("Delivery OneShot: 1 - Delivery already active", data);
            }
        } catch (Exception e) {
            // Lecture readonly échouée — on ne bloque pas ici, la suite refera
            // les mêmes vérifications avec sa propre gestion d'erreur habituelle.
            emitLog("[ONESHOT] pré-check deliveryActive ERR (non bloquant): " + e.getMessage());
        }

        // ✅ Vérifier net/gross avant démarrage — diagnostic reset automatique si négatif
        // (retour d'air après livraison précédente, ex: -0.1L). Attribué à
        // lastNumeroLivraison (le WO de la livraison PRÉCÉDENTE, pas celui-ci) car
        // c'est le résidu de cette livraison-là qui est nettoyé. Le flux média est
        // maintenant déterminé avant cet appel (probeSerial confirmé en amont via
        // resolveOrCreateForNode), donc plus de risque de saturer un transport
        // instable comme c'était le cas quand cet appel était différé.
        // ⚠️ Sûr d'être exécuté ici uniquement : le pré-check ci-dessus vient de
        // confirmer qu'aucune livraison n'est active.
        try {
            ApiResult resetCheck = api_diagnosticReset();
            if (resetCheck != null && resetCheck.data != null
                    && resetCheck.data.optBoolean("reset_done", false)) {
                emitLog("[ONESHOT] diagnostic reset effectué avant démarrage — "
                    + resetCheck.data.optString("msg", ""));
            }
        } catch (Exception e) {
            emitLog("[ONESHOT] diagnostic reset check ERR (non bloquant): " + e.getMessage());
        }
        
 // ✅ Mémoriser le NUM (WorkOrder) pour l’UI: delivery_uid = NUM-ticketNo
 if (numero_livraison != null && !numero_livraison.trim().isEmpty()) {
     lastNumeroLivraison = numero_livraison.trim();
 }
 // ✅ Nouvelle livraison — remettre le cumul logiciel à zéro. Tout ce qui a été
 // accumulé par le reset diagnostic ci-dessus appartenait à la livraison
 // PRÉCÉDENTE (résidu nettoyé avant de démarrer celle-ci) — pas à celle-ci.
 // Sûr ici : le pré-check plus haut a confirmé qu'aucune livraison n'est active.
 cumulativeCorrectedNetL = 0.0;
 cumulativeCorrectedGrossL = 0.0;
 pulserResetCount = 0;
 // ✅ AJOUTÉ (12 août 2026) — invalide le cache du ticket# pour cette
 // NOUVELLE livraison — sera relu une seule fois au prochain appel,
 // puis réutilisé sans nouvelle communication tant que la livraison
 // coule.
 cachedTicketNo23 = null;
try {
            int[] ds0 = lcpDeliveryStatus();
            int delStatus0 = ds0[0];
            int delCode0 = ds0[1];

            boolean ticketPending0 = (delCode0 & DC_TICKET_PENDING) != 0;
            boolean deliveryActive0 = (delCode0 & DC_DELIVERY_ACTIVE) != 0;

            String ticketNo = readTicketNo23();
            String saleNo = readSaleNo22();
            String serialId = decodeAzString(lcpGetField(FIELD_SERIAL_ID));
            String deliveryUid = (numero_livraison == null ? "" : numero_livraison) + "-" + (ticketNo == null || ticketNo.isEmpty() ? "?" : ticketNo);

            // ✅ FIX : pousser immédiatement ticket_no/delivery_uid à l'UI du tab.
            // Avant ce fix, seul requestStatus() (poll périodique) appelait
            // listener.onTicketInfo(...) — donc après un redémarrage suite à
            // reconnexion (DeliveryController recréé, lastNumeroLivraison vide),
            // le tab affichait le ticket_no du registre mais delivery_uid restait
            // "—" jusqu'au prochain poll naturel, au lieu d'être mis à jour tout
            // de suite quand le oneshot calcule sa propre valeur ici.
            try {
                if (listener != null) listener.onTicketInfo(ticketNo, deliveryUid);
            } catch (Exception ignored) {}

            // TickBus publish ds/dc change (net/gross unchanged)
            try {
                LastTick prev = lastTick;
                double net = (prev != null) ? prev.net : 0.0;
                double gross = (prev != null) ? prev.gross : 0.0;
                publishTickIfChanged(net, gross, -1, -1, delStatus0, delCode0, state);
            } catch (Exception ignored) {}

            // ✅ Filet de sécurité — le pré-check en haut de méthode couvre déjà ce
            // cas normalement ; conservé ici en cas de changement d'état entre les
            // deux lectures (fenêtre de course rare mais possible).
            if (deliveryActive0) {
                JSONObject data = new JSONObject();
                safeJsonPut(data, "numero_livraison", numero_livraison);
                safeJsonPut(data, "ticket_no", ticketNo);
                safeJsonPut(data, "sale_no", saleNo);
                safeJsonPut(data, "serial_id", serialId);
                safeJsonPut(data, "delivery_uid", deliveryUid);
                safeJsonPut(data, "deliveryActive", 1);
                safeJsonPut(data, "ticketPending", ticketPending0 ? 1 : 0);
                safeJsonPut(data, "armed", 0);
                safeJsonPut(data, "state", state.name());
                safeJsonPut(data, "live_status", "LIVE: Delivery already active");
                safeJsonPut(data, "available_actions", actionsContinueTerminate());
                return ApiResult.ok("Delivery OneShot: 1 - Delivery already active", data);
            }

            boolean autoAAttempted = false;
            boolean autoASuccess = false;

            if (ticketPending0) {
                autoAAttempted = true;
                try { doAlignOrRecoverFull(); } catch (Exception ignore) {}

                int[] dsA = lcpDeliveryStatus();
                int delStatusA = dsA[0];
                int delCodeA = dsA[1];

                boolean ticketPendingA = (delCodeA & DC_TICKET_PENDING) != 0;
                boolean deliveryActiveA = (delCodeA & DC_DELIVERY_ACTIVE) != 0;
                autoASuccess = !ticketPendingA;

                // TickBus publish ticket pending changes
                try {
                    LastTick prev = lastTick;
                    double net = (prev != null) ? prev.net : 0.0;
                    double gross = (prev != null) ? prev.gross : 0.0;
                    publishTickIfChanged(net, gross, -1, -1, delStatusA, delCodeA, state);
                } catch (Exception ignored) {}

                if (ticketPendingA || deliveryActiveA) {
                    JSONObject data = new JSONObject();
                    safeJsonPut(data, "numero_livraison", numero_livraison);
                    safeJsonPut(data, "ticket_no", ticketNo);
                    safeJsonPut(data, "sale_no", saleNo);
                    safeJsonPut(data, "serial_id", serialId);
                    safeJsonPut(data, "delivery_uid", deliveryUid);
                    safeJsonPut(data, "autoA_attempted", 1);
                    safeJsonPut(data, "autoA_success", autoASuccess ? 1 : 0);
                    safeJsonPut(data, "next", "A");
                    safeJsonPut(data, "armed", 0);
                    safeJsonPut(data, "state", DeliveryState.CONNECTED.name());
                    safeJsonPut(data, "live_status", "LIVE: CONNECTED - Ticket pending");
                    JSONArray a = new JSONArray();
                    a.put("ALIGN_A");
                    safeJsonPut(data, "available_actions", a);

                    DeliveryLogStore store = this.logStore;
                    if (store != null && serialId != null && !serialId.isEmpty() && ticketNo != null && !ticketNo.isEmpty()) {
                        store.upsertSummaryAsync(serialId, ticketNo, saleNo, "TICKET_PENDING", DeliveryLogStore.SOURCE_API, null, null, null);
                    }
                    return ApiResult.ok("Delivery OneShot: 1 - Ticket pending (auto-A attempted)", data);
                }
            }

            ensureDigits();
            double scale = Math.pow(10, cachedDigits);

            int idx0 = product1to16 - 1;
            lcpSetField(FIELD_ACTIVE_PRODUCT, new byte[]{(byte) idx0});

            writePresetNet_WithCacheOrFallback(presetNetL);

            long presetRawU = beI32(lcpGetField(FIELD_PRESET_NET)) & 0xFFFFFFFFL;
            double presetApplied = presetNetL <= 0.0 ? 0.0 : (presetRawU / scale);
            double tol = 1.0 / scale;

            // ✅ Si preset=0 (plein complet) — skip vérification mismatch
            if (presetNetL > 0.0 && Math.abs(presetApplied - presetNetL) > (tol * 1.5)) {
                JSONObject d = new JSONObject();
                safeJsonPut(d, "preset_requested", presetNetL);
                safeJsonPut(d, "preset_applied", presetApplied);
                safeJsonPut(d, "decimals", cachedDigits);
                safeJsonPut(d, "preset_raw_u32", presetRawU);
                return ApiResult.fail("Delivery OneShot: 0 - Preset mismatch", "PRESET_MISMATCH", d);
            }

            String jobId = UUID.randomUUID().toString();
            ApiJob job = new ApiJob(jobId);
            job.numeroLivraison = numero_livraison;
            job.ticketNo = ticketNo;
            job.saleNo = saleNo;
            job.serialId = serialId;
            job.deliveryUid = deliveryUid;
            job.compartment = compartment;
            job.productNumber = product1to16;
            
 job.media = resolveActiveMedia();
job.presetNetL_requested = presetNetL;
            job.presetNetL_applied = presetApplied;
            job.presetRawU32 = presetRawU;
            job.decimals = cachedDigits;
            job.startMs = System.currentTimeMillis();

            synchronized (apiJobs) {
                apiJobs.put(jobId, job);
            }
            lastActiveJobId = jobId; // ✅ mémoriser le dernier jobId actif
            
            // SQLite
            DeliveryLogStore store = this.logStore;
            if (store != null && serialId != null && !serialId.trim().isEmpty() && ticketNo != null && !ticketNo.trim().isEmpty()) {
                store.upsertSummaryAsync(serialId, ticketNo, saleNo, "ARMED", DeliveryLogStore.SOURCE_API, jobId, null, null);
                store.openAttemptAsync(serialId, ticketNo, DeliveryLogStore.SOURCE_API, jobId, attemptId -> {
                    job.attemptId = attemptId;
                    if (attemptId > 0) {
                        store.addEventAsync(attemptId, DeliveryLogStore.LEVEL_INFO, "ONESHOT_ARMED", "Job armed", null);
                    }
                });
            }

            // ❌ RETIRÉ (8 sept 2026, demande Paul — "on veut toujours
            // respecter le processus de livraison... je ne veux plus avoir
            // à faire status quand je sais que je suis en running_flowing")
            // — ce setState optimiste (28 août) réglait un vrai problème
            // (écran figé sur CONNECTED pendant 5-7s entre ARMED et le
            // vrai CMD_RUN) mais en créait un autre, confirmé par deux
            // vraies sessions de terrain : le registre rapporte parfois
            // brièvement RUNNING_FLOWING avec les net/gross RÉSIDUELS de
            // la livraison précédente (pas encore remis à zéro), ce qui
            // déclenchait un faux [DÉBUT-LIVRAISON] suivi d'un faux
            // "fin de livraison" 2s plus tard — sans qu'aucun vrai flux
            // n'ait jamais coulé. Le chauffeur voyait alors RUNNING_FLOWING
            // puis CONNECTÉ, sans comprendre, et devait forcer Status pour
            // enfin voir le vrai démarrage. Cette fonction-ci (nouveau
            // jobId créé juste au-dessus) SAIT avec certitude qu'elle arme
            // du neuf — jamais une reprise — donc il n'y a aucune raison
            // légitime de recopier un net/gross résiduel ici. Remplacé par
            // un vrai statut "armé, en attente" (onLiveStatus seul, sans
            // changer `state`) — l'écran reste vivant sans mentir sur
            // l'état. Le vrai RUNNING_FLOWING se déclenche maintenant
            // exclusivement via les chemins déjà existants et fiables :
            // détection réelle du flux (sawFlowOnOnce, plus bas) ou envoi
            // réel de CMD_RUN (api_deliveryContinue()) — jamais avant.
            if (listener != null) listener.onLiveStatus("LIVE: ARMÉ — départ imminent (en attente du vrai flux)");

            // ✅ VÉRIFICATION EMPIRIQUE — lire net/gross juste après l'armement
            // (writePresetNet), avant tout CMD_RUN, pour savoir si le compteur est
            // déjà à 0 à ce moment précis. Répond à la question : est-ce que
            // Auxiliary+Print (opDiagnosticReset) remet vraiment le compteur à zéro,
            // ou est-ce l'armement d'une nouvelle livraison qui le fait tout seul,
            // ou ni l'un ni l'autre (livraison démarrerait encore avec un résidu) ?
            //
            // ✅ RÉPONSE CONFIRMÉE (4 août 2026, analyse logs terrain + BD) — un
            // forçage de reset avait été ajouté ici sur l'hypothèse qu'une
            // lecture non nulle à ce point = résidu de la livraison précédente
            // qui contaminerait celle-ci. Analyse complète des BD (net/gross
            // réellement poussés vs lus ici) a INFIRMÉ cette hypothèse : à
            // chaque livraison, la valeur finale poussée était TOUJOURS plus
            // basse que cette lecture pré-CMD_RUN (ex. lu=26.8 → poussé=6.7 ;
            // lu=11.7 → poussé=9.9) — impossible pour un compteur qui
            // accumulerait vraiment. Le registre remet bel et bien le compteur
            // à zéro lui-même au moment réel de CMD_RUN ; cette lecture ici
            // n'est qu'un instantané transitoire pris un instant trop tôt
            // (entre l'écriture du preset et l'envoi de CMD_RUN), pas un
            // résidu réel. Le forçage de reset a été retiré — il risquait
            // d'interférer avec la séquence de reset naturelle du registre
            // sans corriger un problème qui n'existait pas. Conservé en
            // lecture seule pour diagnostic futur si besoin.
            try {
                double[] postArmNg = readNetGrossL();
                emitLog("[VERIF-ARMED] net/gross après armement (avant CMD_RUN): net="
                    + postArmNg[0] + " gross=" + postArmNg[1]
                    + " (lecture transitoire — le registre se remet à zéro lui-même à CMD_RUN, voir note ci-dessus)");
            } catch (Exception e) {
                emitLog("[VERIF-ARMED] lecture ERR (non bloquant): " + e.getMessage());
            }

            JSONObject data = new JSONObject();
            safeJsonPut(data, "jobId", jobId);
 safeJsonPut(data, "media", (job.media == null ? resolveActiveMedia() : job.media));
            safeJsonPut(data, "numero_livraison", numero_livraison);
            safeJsonPut(data, "ticket_no", ticketNo);
            safeJsonPut(data, "sale_no", saleNo);
            safeJsonPut(data, "serial_id", serialId);
            safeJsonPut(data, "delivery_uid", deliveryUid);
            safeJsonPut(data, "autoA_attempted", autoAAttempted ? 1 : 0);
            safeJsonPut(data, "autoA_success", autoASuccess ? 1 : 0);
            safeJsonPut(data, "preset_requested", presetNetL);
            safeJsonPut(data, "preset_applied", presetApplied);
            safeJsonPut(data, "decimals", cachedDigits);
            safeJsonPut(data, "armed", 1);
            // ✅ CORRIGÉ (8 sept 2026) — state.name() reste honnête ici :
            // depuis le retrait du setState(RUNNING_FLOWING) optimiste
            // ci-dessus, ce champ reflète le VRAI état du contrôleur au
            // moment de l'armement (généralement encore CONNECTED, en
            // attente du vrai CMD_RUN) — jamais forcé.
            safeJsonPut(data, "state", state.name());
            safeJsonPut(data, "live_status", liveStatusArmed());
            safeJsonPut(data, "available_actions", actionsContinueTerminate());

            try {
                com.pa.lcr.lcp.log.LogBus.api(resolveLcpNode(), String.format(
                    "[ÉTAPE 1/5 ARMÉ] produit=%d preset demandé=%.1f appliqué=%.1f ticket(sale)=%s — en attente de CONTINUER — jobId=%s",
                    product1to16, presetNetL, presetApplied, (ticketNo == null || ticketNo.isEmpty()) ? "?" : ticketNo, jobId));
            } catch (Throwable ignoredEtape1) {}
            return ApiResult.ok("Delivery OneShot: 1 - ARMED (preset OK, waiting)", data);

        } catch (Exception e) {
            JSONObject d = new JSONObject();
            safeJsonPut(d, "detail", (e.getMessage() != null) ? e.getMessage() : "");
            tagErrorLevel(d, "LCP", "api_deliveryOneShotStart", e);
            return ApiResult.fail("Delivery OneShot: 0 - orchestration error", "ONESHOT_FAIL", d);
        }
    }

    // ✅ Correctif "Continue 2 fois": cache RUNNING immédiat + DB event
    public ApiResult api_deliveryContinue(String jobId) {
        ApiJob job;
        synchronized (apiJobs) { job = apiJobs.get(jobId); }
        if (job == null) return ApiResult.fail("Continue: 0 - Job unknown", "JOB_NOT_FOUND");
        try {
            // DIAGNOSTIC (21 oct 2026) — livraisons 368/369 : le registre a
            // annoncé "preset net atteint + fin demandée" ~7 s après CMD_RUN,
            // sans aucun litre. Cause non établie. Une seule lecture AVANT le
            // RUN (le registre ne coule pas encore, aucune contention avec le
            // tick rapide) pour garder la preuve de l'état de départ.
            try {
                long presetRawAvant = beI32(lcpGetField(FIELD_PRESET_NET)) & 0xFFFFFFFFL;
                int[] dsAvant = lcpDeliveryStatus();
                com.pa.lcr.lcp.log.LogBus.api(resolveLcpNode(), String.format(
                    "[RUN-AVANT] jobId=%s preset #6 brut=%d ds=0x%04X dc=0x%04X (lecture juste avant CMD_RUN)",
                    jobId, presetRawAvant, dsAvant[0], dsAvant[1]));
            } catch (Throwable ignoreDiag) {}
            runDemarrageVu = false;
            runEnvoyeMs = System.currentTimeMillis();
            runJobIdSuivi = jobId;
            lcpIssueCommand(CMD_RUN);
            try {
                com.pa.lcr.lcp.log.LogBus.api(resolveLcpNode(),
                    "[ÉTAPE 2/5 RUN ENVOYÉ] CMD_RUN transmis au registre — attente du démarrage (bit « livraison active ») — jobId=" + jobId);
            } catch (Throwable ignoredEtape2) {}
            long now = System.currentTimeMillis();
            continueGraceUntilMs = now + CONTINUE_GRACE_MS;
            job.continueGraceUntilMs = now + CONTINUE_GRACE_MS;
            setState(DeliveryState.RUNNING_FLOWING);
            // DIAGNOSTIC — suivi après RUN SANS aucune lecture au registre :
            // recopie seulement le dernier tick déjà publié par le tick rapide
            // (aucun trafic ajouté pendant la livraison).
            final long runMsDiag = now;
            final String jobIdDiag = jobId;
            final int nodeDiag = resolveLcpNode();
            Thread diagT = new Thread(() -> {
                final long[] pausesMs = {300, 700, 1000, 2000, 2000, 2000, 2000}; // démarrage observé entre +4,9 s et +6,0 s : avertir seulement à +10 s
                long cumul = 0;
                for (long pause : pausesMs) {
                    try { Thread.sleep(pause); } catch (InterruptedException ie) { return; }
                    cumul += pause;
                    try {
                        LastTick lt = lastTick;
                        if (lt == null) {
                            com.pa.lcr.lcp.log.LogBus.api(nodeDiag, "[RUN-SUIVI] +" + cumul + "ms jobId=" + jobIdDiag + " aucun tick");
                        } else {
                            com.pa.lcr.lcp.log.LogBus.api(nodeDiag, String.format(
                                "[RUN-SUIVI] +%dms jobId=%s état=%s ds=0x%04X dc=0x%04X net=%.1f gross=%.1f (âge tick %dms)",
                                cumul, jobIdDiag, state.name(), lt.delStatus, lt.delCode, lt.net, lt.gross,
                                System.currentTimeMillis() - lt.tsMs));
                        }
                    } catch (Throwable ignoreDiag) {}
                }
                try {
                    if (!registreADemarreApresRun(jobIdDiag)) {
                        com.pa.lcr.lcp.log.LogBus.api(nodeDiag, "[ÉTAPE 3/5 ⚠ NON DÉMARRÉE] +" + cumul
                            + " ms après CMD_RUN le registre n'a toujours pas indiqué « livraison active » — " + resumeDernierTick()
                            + " — jobId=" + jobIdDiag);
                    }
                } catch (Throwable ignoredWd) {}
            }, "run-suivi-diag");
            diagT.setDaemon(true);
            diagT.start();

            // ✅ La détection négatif ad-hoc qui était ici a été retirée — remplacée
            // par la détection officielle du Delivery Status bit 0x0040 dans
            // requestStatus() (checkPulserReversalAndCorrect()), qui se base sur le
            // signal natif du protocole LCR-II plutôt qu'un simple test de signe,
            // et qui s'applique peu importe le moment où le retour d'air survient
            // (pas seulement au clic du bouton Continue).

            try { job.ticketNo = readTicketNo23Uncached(); } catch (Exception ignored) {}
            try { job.saleNo = readSaleNo22(); } catch (Exception ignored) {}

            // Mettre à jour le cache JobGet immédiatement
            try {
                JSONObject cached = (job.lastOkData != null) ? safeJsonCopy(job.lastOkData) : new JSONObject();
                if (cached == null) cached = new JSONObject();

                safeJsonPut(cached, "jobId", jobId);
                safeJsonPut(cached, "numero_livraison", job.numeroLivraison);
                safeJsonPut(cached, "ticket_no", job.ticketNo);
                safeJsonPut(cached, "sale_no", job.saleNo);
                safeJsonPut(cached, "delivery_uid", job.deliveryUid);
                safeJsonPut(cached, "deliveryActive", 0);
                safeJsonPut(cached, "flowActive", 0);
                safeJsonPut(cached, "ticketPending", 0);
                safeJsonPut(cached, "state_job", "RUNNING");
                safeJsonPut(cached, "armed", 0);
                safeJsonPut(cached, "state", DeliveryState.RUNNING_FLOWING.name());
                safeJsonPut(cached, "pause_active", 1);
                safeJsonPut(cached, "pause_reason", "WAIT_FLOW_ON");
                safeJsonPut(cached, "flow_off_age_ms", 0L);
                safeJsonPut(cached, "flow_off_confirmed", 0);
                safeJsonPut(cached, "continue_grace_ms_left", Math.max(0L, job.continueGraceUntilMs - now));
                safeJsonPut(cached, "next_poll_ms", API_JOB_MIN_POLL_MS);
                safeJsonPut(cached, "live_status", "LIVE: RUNNING_FLOWING (Flow OFF - waiting progression)");

                JSONArray a0 = new JSONArray();
                a0.put("CONTINUER");
                a0.put("TERMINER");
                safeJsonPut(cached, "available_actions", a0);

                job.lastOkData = safeJsonCopy(cached);
                job.lastOkMsg = "Job: 1 - RUNNING";
                job.nextAllowedReadMs = now + API_JOB_MIN_POLL_MS;
            } catch (Exception ignored) {}

            // SQLite
            DeliveryLogStore store = this.logStore;
            if (store != null && job.serialId != null && !job.serialId.isEmpty()
                    && job.ticketNo != null && !job.ticketNo.isEmpty()) {

                store.upsertSummaryAsync(job.serialId, job.ticketNo, job.saleNo, "RUN_SENT", DeliveryLogStore.SOURCE_API, jobId, null, null);
                if (job.attemptId > 0) {
                    store.addEventAsync(job.attemptId, DeliveryLogStore.LEVEL_INFO, "CONTINUE_RUN_SENT", "RUN sent", null);
                }
            }

            JSONObject data = new JSONObject();
            safeJsonPut(data, "jobId", jobId);
 safeJsonPut(data, "media", (job.media == null ? resolveActiveMedia() : job.media));
            safeJsonPut(data, "numero_livraison", job.numeroLivraison);
            safeJsonPut(data, "ticket_no", job.ticketNo);
            safeJsonPut(data, "sale_no", job.saleNo);
            safeJsonPut(data, "delivery_uid", job.deliveryUid);
            safeJsonPut(data, "armed", 0);
            safeJsonPut(data, "live_status", "LIVE: RUNNING_FLOWING (Flow OFF - waiting progression)");

            return ApiResult.ok("Continue: 1 - RUN sent", data);

        } catch (Exception e) {
            DeliveryLogStore store = this.logStore;
            if (store != null && job.attemptId > 0) {
                store.addEventAsync(job.attemptId, DeliveryLogStore.LEVEL_ERROR, "CONTINUE_RUN_FAIL",
                        "RUN failed: " + safeMsg(e), null);
            }
            JSONObject d = new JSONObject();
            safeJsonPut(d, "detail", (e.getMessage() != null) ? e.getMessage() : "");
            tagErrorLevel(d, "LCP", "api_deliveryContinue", e);
            return ApiResult.fail("Continue: 0 - RUN failed", "RUN_FAIL", d);
        }
    }

    public ApiResult api_deliveryTerminate(String jobId) {
        ApiJob job;
        synchronized (apiJobs) { job = apiJobs.get(jobId); }
        if (job == null) return ApiResult.fail("Terminate: 0 - Job unknown", "JOB_NOT_FOUND");

        try { lcpIssueCommand(CMD_END); } catch (Exception ignore) {}

        try { job.ticketNo = readTicketNo23Uncached(); } catch (Exception ignored) {}
        try { job.saleNo = readSaleNo22(); } catch (Exception ignored) {}

        // Cache "ENDING" immédiat
        try {
            long now = System.currentTimeMillis();
            JSONObject cached = (job.lastOkData != null) ? safeJsonCopy(job.lastOkData) : new JSONObject();
            if (cached == null) cached = new JSONObject();

            safeJsonPut(cached, "jobId", jobId);
            safeJsonPut(cached, "numero_livraison", job.numeroLivraison);
            safeJsonPut(cached, "ticket_no", job.ticketNo);
            safeJsonPut(cached, "sale_no", job.saleNo);
            safeJsonPut(cached, "delivery_uid", job.deliveryUid);
            safeJsonPut(cached, "armed", 0);
            safeJsonPut(cached, "live_status", "LIVE: ENDING");

            job.lastOkData = safeJsonCopy(cached);
            job.lastOkMsg = (job.lastOkMsg != null) ? job.lastOkMsg : "Job: 1 - RUNNING";
            job.nextAllowedReadMs = now + API_JOB_MIN_POLL_MS;
        } catch (Exception ignored) {}

        // SQLite
        DeliveryLogStore store = this.logStore;
        if (store != null && job.serialId != null && !job.serialId.isEmpty()
                && job.ticketNo != null && !job.ticketNo.isEmpty()) {

            store.upsertSummaryAsync(job.serialId, job.ticketNo, job.saleNo, "END_SENT", DeliveryLogStore.SOURCE_API, jobId, null, null);
            if (job.attemptId > 0) {
                store.addEventAsync(job.attemptId, DeliveryLogStore.LEVEL_INFO, "TERMINATE_END_SENT", "END sent", null);
            }
        }

        JSONObject data = new JSONObject();
        safeJsonPut(data, "jobId", jobId);
 safeJsonPut(data, "media", (job.media == null ? resolveActiveMedia() : job.media));
        safeJsonPut(data, "numero_livraison", job.numeroLivraison);
        safeJsonPut(data, "ticket_no", job.ticketNo);
        safeJsonPut(data, "sale_no", job.saleNo);
        safeJsonPut(data, "delivery_uid", job.deliveryUid);
        safeJsonPut(data, "armed", 0);
        safeJsonPut(data, "live_status", "LIVE: ENDING");

        return ApiResult.ok("Terminate: 1 - END sent", data);
    }
    public ApiResult api_deliveryStatusB() {
        // ✅ FIX (13 août 2026, demande Paul — "dans deliveryB sur ServerAPI,
        // il a le devoir de valider s'il y a une opération en cours pour ne
        // pas la courcircuiter") — trouvé : cette méthode faisait TOUJOURS
        // sa propre séquence complète d'I/O (GET_DELIVERY_STATUS + 2x
        // GET_FIELD + GET_MACHINE_STATUS via readFullStatus), peu importe si
        // une livraison RUNNING_FLOWING/RUNNING_PAUSED était déjà activement
        // suivie par le tick interne — en concurrence directe pour le même
        // verrou, exactement l'isolation que RUNNING_FLOWING est censé
        // avoir. Accessible via bouton STATUS_B ET via la route HTTP
        // POST /v1/delivery/B (ApiServer) — donc n'importe quel appelant
        // externe (FSM/PCF) pouvait aussi court-circuiter le flow.
        // Corrigé : si une livraison est déjà en cours, on sert directement
        // le dernier tick connu (lastTick, déjà publié par le tick interne
        // 200ms) — ZÉRO appel au registre. Le tick reste la seule source
        // pendant l'écoulement, comme demandé — ce court-circuit ne fait
        // que LIRE ce qu'il a déjà produit, jamais l'interrompre.
        if (state == DeliveryState.RUNNING_FLOWING || state == DeliveryState.RUNNING_PAUSED) {
            LastTick t = lastTick;
            if (t != null) {
                JSONObject data = new JSONObject();
                int delCode = t.delCode;
                boolean deliveryActive = (delCode & DC_DELIVERY_ACTIVE) != 0;
                boolean flowActive     = (delCode & DC_FLOW_ACTIVE) != 0;
                boolean ticketPending  = (delCode & DC_TICKET_PENDING) != 0;

                safeJsonPut(data, "deliveryActive", deliveryActive ? 1 : 0);
                safeJsonPut(data, "flowActive",     flowActive ? 1 : 0);
                safeJsonPut(data, "ticketPending",  ticketPending ? 1 : 0);
                safeJsonPut(data, "net",            t.net);
                safeJsonPut(data, "gross",           t.gross);
                safeJsonPut(data, "net_l",           t.net);
                safeJsonPut(data, "gross_l",         t.gross);
                safeJsonPut(data, "decimals",        cachedDigits);
                safeJsonPut(data, "delCode",         delCode);
                safeJsonPut(data, "state",           state.name());
                safeJsonPut(data, "ts_ms",           System.currentTimeMillis());
                safeJsonPut(data, "source",          "cached_tick_no_io");
                if (lastActiveJobId != null) safeJsonPut(data, "jobId", lastActiveJobId);
                try {
                    JSONObject tick = buildTickJsonSnapshot();
                    safeJsonPut(data, "tick", tick);
                } catch (Exception ignored2) {}
                return ApiResult.ok("StatusB: 1 - OK (cached, livraison en cours)", data);
            }
        }
        try {
            // ✅ Lecture directe via withLcpLock (verrou partagé par node) — même verrou que UI
            // PAS de requestStatus()/requestLiveSample() qui lancent des threads async
            // et créent des collisions de trames BT avec le UI
            int[] ds = lcpDeliveryStatus();
            int delCode = ds[1];
            ensureDigits();
            double scale = Math.pow(10, cachedDigits);

            int g = beI32(lcpGetField(FIELD_GROSS_COUNT));
            int n = beI32(lcpGetField(FIELD_NET_COUNT));

            // ✅ FIX CRITIQUE : l'ancien "& 0xFFFFFFFFL" forçait une interprétation
            // NON SIGNÉE — un retour d'air légitime (n=-18 par exemple) devenait
            // 4294967278 au lieu de -18, et ce faux "sanity check" ne faisait que
            // masquer le symptôme (en clampant à -1.0) sans jamais préserver la
            // vraie valeur négative dont checkPulserReversalAndCorrect() a besoin.
            // beI32() retourne déjà un int correctement signé — diviser directement
            // préserve le signe. Un vrai sanity check reste utile pour détecter une
            // corruption réelle (valeur absurdement grande dans un sens ou l'autre),
            // mais un retour d'air modeste (quelques litres négatifs) est légitime
            // et ne doit jamais être clampé.
            double netL   = n / scale;
            double grossL = g / scale;
            if (Math.abs(netL) > 1_000_000.0)   netL   = -1.0;
            if (Math.abs(grossL) > 1_000_000.0) grossL = -1.0;

            // Mettre à jour lastDev/PrnStatus depuis un readFullStatus non-intrusif
            try {
                FullStatus fs = readFullStatus("api_statusB");
                lastDevStatusKnown = fs.devStatus;
                lastPrnStatusKnown = fs.prnStatus;

            } catch (Exception ignored) {}

            boolean deliveryActive = (delCode & DC_DELIVERY_ACTIVE) != 0;
            boolean flowActive     = (delCode & DC_FLOW_ACTIVE) != 0;
            boolean ticketPending  = (delCode & DC_TICKET_PENDING) != 0;

            JSONObject data = new JSONObject();
            safeJsonPut(data, "deliveryActive",  deliveryActive ? 1 : 0);
            safeJsonPut(data, "flowActive",      flowActive ? 1 : 0);
            safeJsonPut(data, "ticketPending",   ticketPending ? 1 : 0);
            safeJsonPut(data, "net",             netL >= 0 ? netL : JSONObject.NULL);
            safeJsonPut(data, "gross",           grossL >= 0 ? grossL : JSONObject.NULL);
            safeJsonPut(data, "net_l",           netL >= 0 ? netL : JSONObject.NULL);
            safeJsonPut(data, "gross_l",         grossL >= 0 ? grossL : JSONObject.NULL);
            safeJsonPut(data, "decimals",        cachedDigits);
            safeJsonPut(data, "delCode",         delCode);
            safeJsonPut(data, "state",           state != null ? state.name() : "UNKNOWN");
            safeJsonPut(data, "ts_ms",           System.currentTimeMillis());
            // ✅ jobId — dernier job actif connu
            if (lastActiveJobId != null) safeJsonPut(data, "jobId", lastActiveJobId);            

            try {
                JSONObject tick = buildTickJsonSnapshot();
                safeJsonPut(data, "tick", tick);
            } catch (Exception ignored2) {}

            return ApiResult.ok("StatusB: 1 - OK", data);

        } catch (Exception e) {
            JSONObject d = new JSONObject();
            safeJsonPut(d, "detail", e.getMessage() != null ? e.getMessage() : "");
            return ApiResult.fail("StatusB: 0 - Read error", "STATUS_B_READ_FAIL", d);
        }
    }

    /**
     * Impression custom ligne par ligne via MSG_PRINT_TEXT (0x22).
     * LCR-II : envoie la ligne à l'imprimante série du registre.
     * LC3    : NO-OP (opPrintText est NO-OP dans Lc3Link).
     */
    // ✅ AJOUTÉ (14 août 2026, demande Paul — bouton "Vérifier l'imprimante"
    // dans la section Ticket du tab, "l'imprimante est associée au
    // registre") — fonction PUBLIQUE, dédiée, pour que GET_MACHINE_STATUS
    // (devStatus/prnStatus) reste disponible sur demande explicite,
    // diagnosticable depuis un autre processus si besoin — sans jamais
    // faire partie d'un chemin automatique (tick, keep-alive, flux
    // d'impression). Confirmé aujourd'hui : aucune décision métier ne
    // dépend de devStatus/prnStatus — seule leur AFFICHAGE compte, donc
    // cette lecture reste volontairement isolée, jamais répétée en
    // arrière-plan.
    public ApiResult api_testImprimante() {
        JSONObject d = new JSONObject();
        try {
            LcpLink.MachineStatus ms = withLcpLock(() -> link.opGetMachineStatus());
            boolean prnOffline = (ms.prnStatus & 0x20) != 0;
            boolean prnError   = (ms.prnStatus & 0x40) != 0;
            boolean prnNoPaper = (ms.prnStatus & 0x10) != 0;
            boolean prnBusy    = (ms.prnStatus & 0x80) != 0;
            safeJsonPut(d, "prnStatus", ms.prnStatus);
            safeJsonPut(d, "prnStatus_hex", String.format("0x%02X", ms.prnStatus));
            safeJsonPut(d, "offline", prnOffline);
            safeJsonPut(d, "error", prnError);
            safeJsonPut(d, "noPaper", prnNoPaper);
            safeJsonPut(d, "busy", prnBusy);
            String verdict;
            if (prnError) verdict = "❌ Erreur détectée avec le processeur d'impression — vérification physique nécessaire";
            else if (prnOffline) verdict = "❌ Imprimante hors ligne";
            else if (prnNoPaper) verdict = "⚠️ Imprimante à court de papier";
            else if (prnBusy) verdict = "⏳ Imprimante occupée — en train d'imprimer";
            else verdict = "✅ Imprimante disponible";
            safeJsonPut(d, "verdict", verdict);
            emitLog("[TEST-IMPRIMANTE] prnStatus=0x" + String.format("%02X", ms.prnStatus) + " — " + verdict);
            // ✅ CORRIGÉ (14 août 2026, demande Paul — "dans le support on
            // n'a pas la trace du test") — emitLog() ci-dessus envoie
            // seulement au panneau de log LOCAL du tab (listener.onLog),
            // PAS à Support. LogBus est le vrai système qui alimente
            // Support (confirmé plus tôt aujourd'hui pour les événements
            // média) — manquant ici, corrigé.
            try {
                int nodeForLog = (link != null) ? (link.getToAddr() & 0xFF) : 0;
                com.pa.lcr.lcp.log.LogBus.ui(nodeForLog, "[TEST-IMPRIMANTE] " + verdict
                        + " (prnStatus=0x" + String.format("%02X", ms.prnStatus) + ")");
            } catch (Exception ignored) {}
            return ApiResult.ok(verdict, d);
        } catch (Exception e) {
            safeJsonPut(d, "error_msg", e.getMessage());
            emitLog("[TEST-IMPRIMANTE] ERR: " + e.getMessage());
            try {
                int nodeForLog = (link != null) ? (link.getToAddr() & 0xFF) : 0;
                com.pa.lcr.lcp.log.LogBus.err(nodeForLog, "DeliveryController.api_testImprimante", e);
            } catch (Exception ignored) {}
            return ApiResult.fail("Test imprimante ERR: " + e.getMessage(), "PRINTER_TEST_ERR", d);
        }
    }

    public ApiResult api_printTextLine(String line) {
        JSONObject d = new JSONObject();
        try {
            withLcpLockVoid(() -> { link.opPrintText(line); return null; });
            safeJsonPut(d, "line", line);
            return ApiResult.ok("PrintText: OK", d);
        } catch (Exception e) {
            safeJsonPut(d, "error", e.getMessage());
            return ApiResult.fail("PrintText ERR: " + e.getMessage(), "PRINT_ERR", d);
        }
    }

    /**
     * Scanne les 16 produits (description, code, type) depuis le registre LCR-II.
     * ✅ CORRIGÉ (20 août 2026) — l'ancien commentaire disait "délègue à
     * LcpLink.opScanAllProductNames()" mais c'était faux — cette méthode
     * réimplémente sa propre boucle inline (avec scanInProgress, withLcpLock,
     * activateExclusive). LcpLink.opScanAllProductNames() existe en
     * parallèle mais n'est appelée nulle part — code mort, laissé tel quel
     * comme utilitaire disponible, pas supprimé.
     *
     * Le callback progressLog est appelé à chaque produit lu, depuis le thread BT.
     * Format : "Produit N: description" (N = 1..16).
     *
     * @param progressLog Consumer<String> pour la progression (nullable)
     * @return Map<Integer, String> index 0-based → description (jamais null)
     * @throws java.io.IOException si la communication LCP échoue
     */
    public java.util.List<LcpLink.ProductScanResult> api_scanProductNames(
            LcpLink.ScanProgressCallback progressLog) throws java.io.IOException {
        try {
            withLcpLock(() -> {
                int[] ds = link.opDeliveryStatus();
                int delCode = ds[1];
                if ((delCode & DC_DELIVERY_ACTIVE) != 0)
                    throw new java.io.IOException("api_scanProductNames: livraison active");
                if ((delCode & DC_TICKET_PENDING) != 0) {
                    if (isTicketRequiredNeverPrint()) {
                        emitLog("[SCAN] TicketRequired=2 (jamais imprimer) — attente de 15s sautée "
                            + "(ticketPending ne se videra jamais par conception)");
                    } else if (cachedTicketRequired != 0) {
                        // ✅ AJOUTÉ (21 déc 2026, demande Paul — « l'option est à 1, il faut trouver une solution pour ce mode ») —
                        // logcat 12:41–12:43 : à CHAQUE démarrage, le scan automatique envoyait CMD_PRINT_LAST_TICKET (0x06) parce que
                        // le bit « ticket en attente » restait levé (imprimante du registre hors ligne, le ticket ne se termine jamais) :
                        // le registre réimprimait le dernier ticket (les « codes » sur son imprimante RS-232) à chaque lancement.
                        // Selon la définition LCP du champ #37 : 0 = ticket complet OBLIGATOIRE avant la livraison suivante (seul cas
                        // où le scan doit forcer l'impression) ; 1 = imprimé SI une imprimante est en ligne (rien ne bloque) ; 2 = jamais.
                        // En mode 1 (ou valeur illisible), le scan n'ordonne donc plus d'impression : il continue avec le bit levé,
                        // exactement comme en mode 2.
                        emitLog("[SCAN] TicketRequired=" + cachedTicketRequired + " — ticket en attente, impression NON forcée par le scan "
                            + "(seul le mode 0 l'exige) ; attente de 15s sautée");
                    } else {
                        link.opIssueCommand(CMD_PRINT_LAST_TICKET);
                        long deadline = System.currentTimeMillis() + 15_000;
                        while (System.currentTimeMillis() < deadline) {
                            try { Thread.sleep(300); } catch (Exception ignored) {}
                            if ((link.opDeliveryStatus()[1] & DC_TICKET_PENDING) == 0) break;
                        }
                    }
                }
                return null;
            });
        } catch (java.io.IOException e) {
            throw e;
        } catch (Exception e) {
            throw new java.io.IOException("api_scanProductNames: pré-vérification ERR: " + e.getMessage(), e);
        }

        // ✅ FIX CRITIQUE (11 août 2026, demande Paul — "on est revenu avec
        // timeout verrou, la je vais te faire chercher longtemps") — trouvé
        // en traçant l'horodatage exact : le scan des 16 produits tenait le
        // VERROU PARTAGÉ en continu pendant TOUTE sa durée (une seule
        // grande section withLcpLock, comme avant ce fix). Si le registre
        // est lent à répondre (confirmé toute la journée — plusieurs
        // allers-retours 0x7D par lecture), un scan de 16 produits peut
        // légitimement dépasser 15 secondes — et TOUT le reste (sondage
        // périodique, CUMUL-WO, pré-vérification de démarrage de
        // livraison) qui a besoin du même verrou pendant ce temps expirait
        // réellement, pas à cause d'une fuite, mais parce qu'une opération
        // légitime le tenait trop longtemps d'un coup. Corrigé : chaque
        // produit obtient maintenant son PROPRE verrou court (pris et
        // relâché individuellement), laissant le reste de l'app s'intercaler
        // entre chaque lecture plutôt que d'attendre la fin du scan complet.
        try {
            Integer originalIdxObj = withLcpLock(() -> {
                byte[] curRaw = link.opGetField(0);
                return (curRaw != null && curRaw.length > 0) ? (curRaw[0] & 0xFF) : 0;
            });
            int originalIdx = originalIdxObj != null ? originalIdxObj : 0;
            java.util.List<LcpLink.ProductScanResult> result = new java.util.ArrayList<>();
            scanInProgress = true;
            try {
                for (int idx = 0; idx < 16; idx++) {
                    final int fIdx = idx;
                    String desc;
                    // ✅ CORRIGÉ (20 août 2026, demande Paul — "assure-toi
                    // que tout est OK") — trouvé : c'est CE scan-ci, pas
                    // celui de LcpLink.opScanAllProductNames(), qui est
                    // réellement appelé par le tab (api_scanProductNames()).
                    // Mon ajout plus tôt aujourd'hui du code (#1) et du type
                    // (#94) dans LcpLink n'était donc jamais exécuté en
                    // pratique — corrigé ici, au vrai point d'entrée.
                    String[] codeHolder = {""};
                    int[] typeHolder = {-1};
                    try {
                        desc = withLcpLock(() -> {
                            link.opSetField(0, new byte[]{(byte) fIdx});
                            try { Thread.sleep(80); } catch (Exception ignored) {}
                            String d = "";
                            try {
                                byte[] f11 = link.opGetField(11);
                                if (f11 != null && f11.length > 0)
                                    d = new String(f11, java.nio.charset.StandardCharsets.US_ASCII)
                                            .replace("\0", "").trim();
                            } catch (Exception ignored) {}
                            try {
                                byte[] f1 = link.opGetField(1);
                                if (f1 != null && f1.length > 0)
                                    codeHolder[0] = new String(f1, java.nio.charset.StandardCharsets.US_ASCII)
                                            .replace("\0", "").trim();
                            } catch (Exception ignored) {}
                            try {
                                byte[] f94 = link.opGetField(94);
                                if (f94 != null && f94.length > 0) typeHolder[0] = f94[0] & 0xFF;
                            } catch (Exception ignored) {}
                            return d;
                        });
                    } catch (Exception e) {
                        desc = "";
                    }
                    result.add(new LcpLink.ProductScanResult(idx + 1, desc, codeHolder[0], typeHolder[0]));
                    if (progressLog != null) progressLog.onProduct("Produit " + (idx + 1) + ": " + desc);
                }
            } finally {
                scanInProgress = false;
                try {
                    withLcpLockVoid(() -> { link.opSetField(0, new byte[]{(byte) originalIdx}); return null; });
                } catch (Exception ignored) {}
            }
            return result;
        } catch (java.io.IOException e) {
            throw e;
        } catch (Exception e) {
            throw new java.io.IOException("api_scanProductNames ERR: " + e.getMessage(), e);
        }
    }

        public ApiResult api_printerStatus() {
        try {
            int prn = lastPrnStatusKnown;
            int dev = lastDevStatusKnown;
            int tick_no = -1;
            boolean tickPending = false;

            // Lire delCode pour ticketPending
            try {
                int[] ds = lcpDeliveryStatus();
                int delCode = ds[1];
                tickPending = (delCode & DC_TICKET_PENDING) != 0;
                tick_no = beI32(lcpGetField(FIELD_TICKET_NUMBER));
            } catch (Exception ignored) {}

            // Interpréter prnStatus
            boolean prnOnline  = (prn == 0);
            boolean prnOffline = (prn & 64) != 0;

            boolean devError   = (dev > 0) && (dev != 1) && (dev != 32) && (dev != 33);

            String prnLabel;
            if (prn < 0)        prnLabel = "UNKNOWN";
            else if (prnOnline) prnLabel = "ONLINE";
            else if (prnOffline)prnLabel = "OFFLINE";
            else                prnLabel = "ERROR";

            String status;
            if (tickPending && prnOffline)  status = "TICKET_PENDING_PRINTER_OFFLINE";
            else if (tickPending)            status = "TICKET_PENDING";
            else if (prnOffline)             status = "PRINTER_OFFLINE";
            else if (devError)               status = "DEVICE_ERROR";
            else                             status = "OK";

            JSONObject data = new JSONObject();
            safeJsonPut(data, "status",        status);
            safeJsonPut(data, "printer",       prnLabel);
            safeJsonPut(data, "prnStatus",     prn);
            safeJsonPut(data, "devStatus",     dev);
            safeJsonPut(data, "prnOnline",     prnOnline ? 1 : 0);
            safeJsonPut(data, "prnOffline",    prnOffline ? 1 : 0);
            safeJsonPut(data, "devError",      devError ? 1 : 0);
            safeJsonPut(data, "ticketPending", tickPending ? 1 : 0);
            safeJsonPut(data, "ts_ms",         System.currentTimeMillis());
            safeJsonPut(data, "state",         state != null ? state.name() : "UNKNOWN");

            boolean ok = (status.equals("OK") || status.equals("TICKET_PENDING"));
            return ok
                ? ApiResult.ok("Printer: 1 - " + status, data)
                : ApiResult.fail("Printer: 0 - " + status, status, data);

        } catch (Exception e) {
            JSONObject d = new JSONObject();
            safeJsonPut(d, "detail", e.getMessage() != null ? e.getMessage() : "");
            return ApiResult.fail("Printer: 0 - Read error", "PRINTER_READ_FAIL", d);
        }
    }
    
    // 🔜 AMÉLIORATION FUTURE (13 août 2026, discutée avec Paul — "un seul
    // chemin pour une livraison") — cette méthode fait sa propre lecture
    // GET_DELIVERY_STATUS (via lcpDeliveryStatus() plus bas), séparée du
    // tick interne 200ms (liveTickScheduler/requestLiveSampleFast) qui ne
    // lit que net/gross. Deux threads indépendants (celui-ci via
    // DeepLinkHandler.pollJobUntilDone(), et le tick) tapent donc la même
    // instance LcpLink pendant RUNNING_FLOWING — la seule source de
    // contention automatique restante après les fixes du 13 août
    // (GET_MACHINE_STATUS retiré du flow, api_deliveryStatusB() servie
    // depuis lastTick, boucle clearTicketPendingSafeForAlign() bypassée,
    // supervisionFuture désactivé).
    //
    // Piste envisagée, PAS implémentée — nécessite un test dédié avec une
    // vraie livraison qui coule, car ça touche au bit retour d'air
    // (delStatus & 0x0040, DS_TOO_MANY_PULSER_REVERSALS) : faire du tick
    // interne la SEULE source qui lit GET_DELIVERY_STATUS pendant
    // RUNNING_FLOWING/RUNNING_PAUSED (à sa cadence, publié dans lastTick),
    // et faire lire api_deliveryJobGet()/pollJobUntilDone() depuis lastTick
    // au lieu de refaire leur propre lecture — même principe déjà appliqué
    // à api_deliveryStatusB() le 13 août. Bénéfice attendu : élimine le
    // deuxième thread compétiteur pour le verrou LcpLink pendant le flow,
    // et rafraîchirait probablement le bit retour d'air PLUS vite (cadence
    // du tick) plutôt que moins vite. Ne réglerait PAS l'attente elle-même
    // quand le registre répond busy — juste le nombre de compétiteurs qui
    // attendent.
    public ApiResult api_deliveryJobGet(String jobId) {
        ApiJob job;
        synchronized (apiJobs) { job = apiJobs.get(jobId); }
        if (job == null) return ApiResult.fail("Job: 0 - Unknown", "JOB_NOT_FOUND");

        final long now = System.currentTimeMillis();

        // --- Throttle (avoid too fast polling) ---
        if (job.lastOkData != null && now < job.nextAllowedReadMs) {
            JSONObject data = safeJsonCopy(job.lastOkData);
            if (data == null) data = new JSONObject();

            safeJsonPut(data, "stale", true);
            safeJsonPut(data, "stale_reason", "RATE_LIMIT");
            safeJsonPut(data, "next_poll_ms", Math.max(0L, job.nextAllowedReadMs - now));

            // ✅ Bonus: injecter le snapshot TickBus dans JobGet (pour UI FieldService)
            try {
                JSONObject tick = buildTickJsonSnapshot();
                safeJsonPut(data, "tick", tick);
            } catch (Exception ignored) {}

            return ApiResult.ok(job.lastOkMsg != null ? job.lastOkMsg : "Job: 1 - RUNNING", data);
        }

        // ✅ CORRIGÉ (24 sept 2026, demande Paul — confirmé par log réel
        // avec horodatages, ~toutes les 1.3-1.5s pendant TOUTE la durée
        // de RUNNING_FLOWING) — mon commentaire du 23 sept ci-dessus
        // était FAUX : ce bloc n'a jamais été protégé contre
        // RUNNING_FLOWING, seulement contre le rate-limit (throttle
        // plus haut). Confirmé aussi documenté depuis le 13 août
        // (commentaire juste au-dessus de api_deliveryJobGet) comme
        // "la seule source de contention automatique restante" — jamais
        // réglé jusqu'ici. Remplacé readTicketNo23Uncached() (lecture
        // matérielle directe, toujours forcée) — puis DEUXIÈME correctif
        // (24 sept, demande Paul — "ne devrait pas être présent dans le
        // running_flowing, on a déjà tout depuis l'armement, rien de
        // nouveau à apprendre avant la fin") : même mise en cache
        // encore insuffisante, ce bloc entier n'a simplement pas sa
        // place ici pendant le flux. Aligné maintenant sur le PATRON
        // DÉJÀ ÉTABLI juste plus bas (28 août, delStatus/delCode/net/
        // gross via lastTick pendant RUNNING_FLOWING/RUNNING_PAUSED) —
        // ce bloc ticket/sale/produit n'avait jamais reçu ce même
        // traitement. Sauté complètement pendant le flux ; s'exécute
        // normalement hors flux (armement, idle, fin de livraison —
        // où le vrai rafraîchissement se fait déjà ailleurs, via
        // forceRefreshTicketEtSaleNoPourJob()). Se retirer proprement :
        // enlever cette condition ramène ce bloc à son ancien
        // comportement inconditionnel.
        if (state != DeliveryState.RUNNING_FLOWING && state != DeliveryState.RUNNING_PAUSED) {
            try { job.ticketNo = readTicketNo23(); } catch (Exception ignored) {}
            if (job.saleNo == null || job.saleNo.trim().isEmpty()) {
                try { job.saleNo = readSaleNo22(); } catch (Exception ignored) {}
            }
            // ✅ AJOUTÉ (24 août 2026, demande Paul) — même pattern, lu une
            // seule fois par job (jamais relu une fois capturé — même vide,
            // pour ne pas retenter à chaque sondage un champ qui échoue).
            if (job.activeProductType == null) {
                try {
                    byte[] f11 = lcpGetField(11);
                    if (f11 != null && f11.length > 0)
                        job.activeProductDescription = new String(f11, java.nio.charset.StandardCharsets.US_ASCII)
                                .replace("\0", "").trim();
                } catch (Exception ignored) {}
                try {
                    byte[] f1 = lcpGetField(1);
                    if (f1 != null && f1.length > 0)
                        job.activeProductCode = new String(f1, java.nio.charset.StandardCharsets.US_ASCII)
                                .replace("\0", "").trim();
                } catch (Exception ignored) {}
                try {
                    byte[] f94 = lcpGetField(94);
                    job.activeProductType = (f94 != null && f94.length > 0) ? (f94[0] & 0xFF) : -1;
                } catch (Exception ignored) { job.activeProductType = -1; }
            }
        }

        try {
            // ✅ AJOUTÉ (28 août 2026, demande Paul — "je ne veux aucun
            // appel autre que le running_flowing, pas de requête sql, rien
            // pentoute. je veux le plus fidèle possible du registre
            // pendant la livraison") — pendant RUNNING_FLOWING/RUNNING_
            // PAUSED, ZÉRO lecture physique ici (ni GET_DELIVERY_STATUS,
            // ni GET_FIELD net/gross) : ds/g/n dérivés de lastTick, publié
            // exclusivement par le tick rapide (requestLiveSampleFast(),
            // désormais seul lecteur physique pendant le flow — voir aussi
            // requestLiveSample() plus bas, corrigé en même temps). Cette
            // méthode (le "lent", appelée par DeepLinkHandler.
            // pollJobUntilDone()) ne redevient un lecteur réel que hors
            // flow — idle (tab), ou tout au début avant que le tick rapide
            // n'ait publié son premier snapshot.
            boolean flowingNow = (state == DeliveryState.RUNNING_FLOWING
                                || state == DeliveryState.RUNNING_PAUSED);
            LastTick cacheTick = flowingNow ? lastTick : null;

            int[] ds;
            if (cacheTick != null) {
                ds = new int[]{ cacheTick.delStatus, cacheTick.delCode };
            } else {
                ds = lcpDeliveryStatus();
            }
            int delCode = ds[1];

            boolean deliveryActive = (delCode & DC_DELIVERY_ACTIVE) != 0;
            boolean flowActive = (delCode & DC_FLOW_ACTIVE) != 0;
            boolean ticketPending = (delCode & DC_TICKET_PENDING) != 0;

            // ✅ FIX CRITIQUE : détection du retour d'air (pulser reversal) — c'est
            // ICI, dans api_deliveryJobGet(), que le suivi réel pendant RUNNING_FLOWING/
            // RUNNING_PAUSED se fait (via DeepLinkHandler.pollJobUntilDone()), PAS dans
            // requestStatus() où la détection avait été ajoutée initialement. Sans ce
            // check ici, une livraison pouvait se terminer avec un retour d'air jamais
            // corrigé, comme observé (net affiché à 4294967278 au lieu de -18 — voir
            // le second fix juste en dessous). Le bit vient de ds[0], que ce soit une
            // lecture réelle ou (28 août) le cache — comportement identique.
            if (link.isPulserReversalTerminated(ds[0])) {
                checkPulserReversalAndCorrect();
            }

            if (deliveryActive) job.sawDeliveryActiveOnce = true;

            ensureDigits();
            double scale = Math.pow(10, cachedDigits);
            double tol = 1.0 / scale;

            int g, n;
            if (cacheTick != null) {
                g = (int) Math.round(cacheTick.gross * scale);
                n = (int) Math.round(cacheTick.net * scale);
            } else {
                g = beI32(lcpGetField(FIELD_GROSS_COUNT));
                n = beI32(lcpGetField(FIELD_NET_COUNT));
            }

            // ✅ FIX CRITIQUE : "& 0xFFFFFFFFL" force une interprétation NON SIGNÉE —
            // un retour d'air légitime (n=-18 par exemple) devenait 4294967278 au lieu
            // de -18. beI32() retourne déjà un int correctement signé — diviser
            // directement préserve le signe, ce qui est nécessaire pour que la
            // détection de négatif (et donc la correction) fonctionne correctement.
            double netL = n / scale;
            double grossL = g / scale;

            // ✅ AJOUTÉ (13 août 2026, demande Paul — consolidation du
            // chemin, confirmé sûr pour le retour d'air qui reste géré
            // juste au-dessus, indépendamment) — publie cette lecture
            // fraîche (delStatus/delCode/net/gross) dans lastTick, pour que
            // requestLiveSample() (appelée par supervisionFuture) puisse la
            // réutiliser au lieu de refaire sa propre lecture GET_DELIVERY_
            // STATUS quelques centaines de ms plus tard. Élimine le doublon
            // d'I/O à la source, sans toucher à la logique métier de ce job
            // (retour d'air, ticket, cumul — tout ça reste inchangé,
            // juste en dessous).
            try {
                publishTickIfChanged(netL, grossL,
                    lastDevStatusKnown, lastPrnStatusKnown, ds[0], delCode, state);
            } catch (Exception ignored) {}

            
if (deliveryActive && !job.baselineCaptured) {
    job.baselineCaptured = true;

    // ✅ Capture START réel (DE) à partir des TOTAUX registre (#17/#18)
    // ⚠️ SEULE lecture physique restante ici pendant RUNNING_FLOWING (28
    // août 2026) — inévitable : FIELD_GROSS_TOTAL/NET_TOTAL sont des
    // TOTAUX cumulatifs, jamais publiés par lastTick (qui ne porte que
    // net/gross de LA livraison en cours). Se déclenche UNE SEULE fois
    // par job (job.baselineCaptured), au tout premier instant où
    // deliveryActive devient vrai — pas une lecture répétée à chaque
    // poll, donc ne recrée pas la contention corrigée juste au-dessus.
    try {
        job.grossStartRaw = beI32(lcpGetField(FIELD_GROSS_TOTAL));
        job.netStartRaw   = beI32(lcpGetField(FIELD_NET_TOTAL));
    } catch (Exception e0) {
        // fallback ultra-sûr : on se rabat sur les derniers compteurs vus
        job.grossStartRaw = (job.grossTotalRaw != 0) ? job.grossTotalRaw : job.grossEndRaw;
        job.netStartRaw   = (job.netTotalRaw != 0) ? job.netTotalRaw : job.netEndRaw;
    }

    // log BD (snapshot START)
    try {
        DeliveryLogStore store0 = this.logStore;
        if (store0 != null && job.attemptId > 0) {
            JSONObject ev = new JSONObject();
            safeJsonPut(ev, "event", "DELIVERY_START_SNAPSHOT");
            safeJsonPut(ev, "media", job.media == null ? resolveActiveMedia() : job.media);
            safeJsonPut(ev, "gross_start", job.grossStartRaw & 0xFFFFFFFFL);
            safeJsonPut(ev, "net_start", job.netStartRaw & 0xFFFFFFFFL);
            store0.addEventAsync(job.attemptId, DeliveryLogStore.LEVEL_INFO,
                    "DELIVERY_START", "Start snapshot captured", ev.toString());
        }
    } catch (Exception ignored) {}
}

            int d = 0;
            if (job.lastGrossSeen != Integer.MIN_VALUE && job.lastNetSeen != Integer.MIN_VALUE) {
                d = Math.abs(g - job.lastGrossSeen) + Math.abs(n - job.lastNetSeen);
            }
            job.lastGrossSeen = g;
            job.lastNetSeen = n;

            if (d > 0) {
                job.sawFlowOnOnceJob = true;
                job.lastCountsChangeMs = now;
            } else {
                if (job.lastCountsChangeMs == 0L) job.lastCountsChangeMs = now;
            }

            long offAge = job.sawFlowOnOnceJob ? Math.max(0L, now - job.lastCountsChangeMs) : 0L;
            boolean inGrace = (job.continueGraceUntilMs > now);
            boolean flowOffConfirmed = job.sawFlowOnOnceJob && !inGrace && (offAge >= NO_FLOW_CONFIRM_MS);

            boolean pauseActive = false;
            String pauseReason = null;

            if (deliveryActive) {
                if (!job.sawFlowOnOnceJob) {
                    pauseActive = true;
                    pauseReason = "WAIT_FLOW_ON";
                } else if (d == 0) {
                    if (inGrace) {
                        pauseActive = true;
                        pauseReason = "WAIT_PROGRESS_GRACE";
                    } else if (flowOffConfirmed) {
                        pauseActive = true;
                        pauseReason = "FLOW_OFF_CONFIRMED";
                    } else {
                        pauseActive = true;
                        pauseReason = "FLOW_OFF_CONFIRMING";
                    }
                }
            }

            // ✅ (4 août 2026, demande Paul) — pause_reason (dont WAIT_FLOW_ON,
            // l'état "armé mais aucun flux réel encore") n'existait QUE dans le
            // JSON retourné à chaque poll — invisible dans Support/LogBus, donc
            // impossible à confirmer après coup depuis un log texte. Émis
            // maintenant comme événement visible, uniquement au changement
            // (pas à chaque poll, pour éviter le bruit).
            if (!java.util.Objects.equals(pauseReason, job.lastLoggedPauseReason)) {
                job.lastLoggedPauseReason = pauseReason;
                // ✅ CORRIGÉ (23 sept 2026, même demande) — même bug que
                // DEV-STATUS-CHANGE plus haut dans ce fichier :
                // link.getHostAddr() est l'adresse de l'hôte, pas le
                // node du registre. resolveLcpNode() donne le vrai node.
                com.pa.lcr.lcp.log.LogBus.api(resolveLcpNode(),
                    "[PAUSE-REASON] " + (pauseReason == null ? "(aucune — flux actif)" : pauseReason)
                        + " — ticket=" + job.ticketNo + " jobId=" + job.id);
            }

            JSONObject data = new JSONObject();
            safeJsonPut(data, "jobId", jobId);
 safeJsonPut(data, "media", (job.media == null ? resolveActiveMedia() : job.media));
            safeJsonPut(data, "numero_livraison", job.numeroLivraison);
            safeJsonPut(data, "ticket_no", job.ticketNo);
            safeJsonPut(data, "sale_no", job.saleNo);
            safeJsonPut(data, "delivery_uid", job.deliveryUid);

            safeJsonPut(data, "deliveryActive", deliveryActive ? 1 : 0);
            safeJsonPut(data, "flowActive", flowActive ? 1 : 0);
            safeJsonPut(data, "ticketPending", ticketPending ? 1 : 0);

            safeJsonPut(data, "net", netL);
            safeJsonPut(data, "gross", grossL);
            safeJsonPut(data, "decimals", cachedDigits);

            safeJsonPut(data, "preset_requested", job.presetNetL_requested);
            safeJsonPut(data, "preset_applied", job.presetNetL_applied);

            // ✅ AJOUTÉ (24 août 2026, demande Paul) — voir cache job.active*
            // plus haut. Voyage jusqu'à DeepLinkHandler.lastResultJson.payload
            // via r.data — récupérable même si register_products (BD) est
            // vide, pour le repli "BD vierge" du tab.
            safeJsonPut(data, "active_product_description", job.activeProductDescription == null ? JSONObject.NULL : job.activeProductDescription);
            safeJsonPut(data, "active_product_code", job.activeProductCode == null ? JSONObject.NULL : job.activeProductCode);
            safeJsonPut(data, "active_product_type", (job.activeProductType == null || job.activeProductType < 0) ? JSONObject.NULL : job.activeProductType);

            safeJsonPut(data, "delivered_net", deliveryActive ? netL : JSONObject.NULL);

            safeJsonPut(data, "pause_active", pauseActive ? 1 : 0);
            safeJsonPut(data, "pause_reason", (pauseReason == null) ? JSONObject.NULL : pauseReason);

            safeJsonPut(data, "flow_off_age_ms", offAge);
            safeJsonPut(data, "flow_off_confirmed", flowOffConfirmed ? 1 : 0);
            safeJsonPut(data, "continue_grace_ms_left", Math.max(0L, job.continueGraceUntilMs - now));
            safeJsonPut(data, "next_poll_ms", API_JOB_MIN_POLL_MS);

            // ✅ Inclure tick snapshot
            try {
                JSONObject tick = buildTickJsonSnapshot();
                safeJsonPut(data, "tick", tick);
            } catch (Exception ignored) {}

            // ✅ Filet "startingAfterContinue"
            boolean startingAfterContinue = (job.continueGraceUntilMs > now) && !deliveryActive && !job.sawDeliveryActiveOnce;
            if (startingAfterContinue) {
                job.state = "RUNNING";
                safeJsonPut(data, "state_job", "RUNNING");
                safeJsonPut(data, "armed", 0);
                safeJsonPut(data, "state", DeliveryState.RUNNING_FLOWING.name());
                safeJsonPut(data, "pause_active", 1);
                safeJsonPut(data, "pause_reason", "WAIT_FLOW_ON");
                safeJsonPut(data, "live_status", "LIVE: RUNNING_FLOWING (Flow OFF - waiting progression)");

                JSONArray a0 = new JSONArray();
                a0.put("CONTINUER");
                a0.put("TERMINER");
                safeJsonPut(data, "available_actions", a0);

                job.lastOkData = safeJsonCopy(data);
                job.lastOkMsg = "Job: 1 - RUNNING";
                job.nextAllowedReadMs = now + API_JOB_MIN_POLL_MS;
                return ApiResult.ok("Job: 1 - RUNNING", data);
            }

            // PENDING (ARMED)
            if (!deliveryActive && !job.sawDeliveryActiveOnce) {
                job.state = "PENDING";
                safeJsonPut(data, "state_job", "PENDING");
                safeJsonPut(data, "armed", 1);
                safeJsonPut(data, "state", DeliveryState.CONNECTED.name());
                safeJsonPut(data, "live_status", liveStatusArmed());
                safeJsonPut(data, "available_actions", actionsContinueTerminate());

                job.lastOkData = safeJsonCopy(data);
                job.lastOkMsg = "Job: 1 - PENDING";
                job.nextAllowedReadMs = now + API_JOB_MIN_POLL_MS;
                return ApiResult.ok("Job: 1 - PENDING", data);
            }

            // DONE
            // ✅ CORRIGÉ (28 août 2026, demande Paul — "tu es certain que
            // ailleurs il n'y a rien d'autre???") — voir commentaire complet
            // sur ApiJob.notActiveSinceMs. N'entre dans ce bloc (impression,
            // fin de livraison, écriture DB) qu'après confirmation sur une
            // durée réelle écoulée — jamais sur une seule lecture cache.
            boolean notActiveNow = !deliveryActive && job.sawDeliveryActiveOnce;
            if (notActiveNow) {
                if (job.notActiveSinceMs == 0L) job.notActiveSinceMs = now;
            } else {
                job.notActiveSinceMs = 0L;
            }
            boolean notActiveConfirmed = notActiveNow
                && (now - job.notActiveSinceMs) >= INACTIVE_CONFIRM_MS_JOB;
            if (!notActiveNow) {
                // rien — laisse tomber au "RUNNING (normal)" plus bas
            } else if (!notActiveConfirmed) {
                android.util.Log.w("DeliveryController",
                    "api_deliveryJobGet: deliveryActive=false pas encore confirmé ("
                    + (now - job.notActiveSinceMs) + "/" + INACTIVE_CONFIRM_MS_JOB
                    + "ms — probable glitch de lecture, traité comme RUNNING pour ce poll)");
            }
            if (notActiveConfirmed) {
            // ✅ AJOUTÉ (28 août 2026, demande Paul — "pourquoi je vois des
            // lectures tick alors que ça fait un bout que ça devrait être
            // fini") — trouvé : ce bloc DONE construisait déjà
            // "state":"CONNECTED" dans la réponse JSON pour DeepLinkHandler,
            // mais n'appelait JAMAIS setState() — le VRAI état interne du
            // contrôleur restait RUNNING_FLOWING. Le tick rapide
            // (requestLiveSampleFast(), gardé par "state != RUNNING_FLOWING
            // return") continuait donc de tourner indéfiniment après la fin
            // réelle de la livraison, jusqu'à ce qu'un événement extérieur
            // sans lien finisse par corriger l'état. Confirmé par logcat :
            // ~8s de lectures tick après "Livraison terminée", même thread.
            setState(DeliveryState.CONNECTED);

            // ✅ SAFE PRINT: si ticketPending reste à 1, attendre clear; sinon erreur API explicite
            if (ticketPending) {
                boolean ok = waitTicketPendingClearedOrTimeout("api/job/done");
                if (!ok) {
                    job.state = "ERROR";
                    job.err = "PRINT_TIMEOUT";
                    JSONObject dd = new JSONObject();
                    safeJsonPut(dd, "jobId", jobId);
                    safeJsonPut(dd, "ticketPending", 1);
                    safeJsonPut(dd, "state_job", "ERROR");
                    safeJsonPut(dd, "err", "PRINT_TIMEOUT");
                    safeJsonPut(dd, "wait_ms", TICKET_DEVICE_LOOP_MS);
                    safeJsonPut(dd, "live_status", "LIVE: CONNECTED - Ticket pending (PRINT TIMEOUT)");
                    // cache pour cohérence sous rate-limit
                    job.lastOkData = safeJsonCopy(dd);
                    job.lastOkMsg = "Job: 0 - ERROR";
                    job.nextAllowedReadMs = now + API_JOB_BACKOFF_ON_FAIL_MS;
                    return ApiResult.fail("Job: 0 - Print timeout (ticket pending stuck)", "PRINT_TIMEOUT", dd);
                }
                // cleared
                ticketPending = false;
            }

                try { job.ticketNo = readTicketNo23Uncached(); } catch (Exception ignored) {}
                try { job.saleNo = readSaleNo22(); } catch (Exception ignored) {}

                // ✅ FIX (14 août 2026, demande Paul — "ce qui est affiché
                // est ce qui est facturé") — trouvé un écart réel en test
                // terrain : FSM recevait net=10.1L alors que l'écran
                // physique du registre affichait déjà 10.2L. g/n ci-dessus
                // ont été capturés AU MOMENT PRÉCIS où deliveryActive passe
                // à faux — mais un reliquat de débit peut continuer de
                // s'accumuler sur l'affichage physique un court instant de
                // plus (fermeture progressive du solénoïde S1 en mode
                // dwell, documentée dans le PDF Liquid Controls, Field
                // #26/#200). Court délai de stabilisation, puis RELECTURE
                // de confirmation avant de figer les chiffres finaux — si
                // le compteur a encore bougé, c'est LA relecture qui fait
                // foi, jamais la première capture.
                try {
                    Thread.sleep(400);
                    int gConfirm = beI32(lcpGetField(FIELD_GROSS_COUNT));
                    int nConfirm = beI32(lcpGetField(FIELD_NET_COUNT));
                    if (gConfirm != g || nConfirm != n) {
                        emitLog("[FIN-LIVRAISON] Reliquat de débit détecté après arrêt — "
                                + "gross " + g + "→" + gConfirm + ", net " + n + "→" + nConfirm
                                + " (valeur confirmée retenue)");
                    }
                    g = gConfirm;
                    n = nConfirm;
                } catch (Exception e) {
                    // relecture échouée — on garde la première capture plutôt que de bloquer la fin de livraison
                    emitLog("[FIN-LIVRAISON] Relecture de confirmation échouée (" + e.getMessage() + ") — valeur initiale conservée");
                }

                job.state = "DONE";
                job.done = true;
                job.endMs = now;
                job.grossEndRaw = g;
                job.netEndRaw = n;

                try {
                    job.grossTotalRaw = beI32(lcpGetField(FIELD_GROSS_TOTAL));
                    job.netTotalRaw = beI32(lcpGetField(FIELD_NET_TOTAL));
                } catch (Exception ignored) {}

                
JSONObject result = new JSONObject();

// ✅ Media (usb/bt)
String media = (job.media == null) ? resolveActiveMedia() : job.media;

// START totals (snapshot)
long grossStartU = job.grossStartRaw & 0xFFFFFFFFL;
long netStartU   = job.netStartRaw & 0xFFFFFFFFL;

// END totals
long grossEndU = job.grossTotalRaw & 0xFFFFFFFFL;
long netEndU   = job.netTotalRaw & 0xFFFFFFFFL;

// Fallback si start non capturé (cas rare) -> delta 0
if (!job.baselineCaptured) {
    grossStartU = grossEndU;
    netStartU = netEndU;
}

long grossDeltaU = grossEndU - grossStartU;
long netDeltaU   = netEndU - netStartU;

safeJsonPut(result, "media", media);
safeJsonPut(result, "numero_livraison", job.numeroLivraison);
safeJsonPut(result, "ticket_no", job.ticketNo);
safeJsonPut(result, "serial_id", job.serialId);
safeJsonPut(result, "compartment", job.compartment == null ? JSONObject.NULL : job.compartment);
safeJsonPut(result, "product_number", job.productNumber);
safeJsonPut(result, "sale_no", job.saleNo);

String uid = (job.numeroLivraison == null ? "" : job.numeroLivraison) + "-" + job.ticketNo;
job.deliveryUid = uid;
safeJsonPut(result, "delivery_uid", uid);
try { if (listener != null) listener.onTicketInfo(job.ticketNo, uid); } catch (Exception ignored) {}

safeJsonPut(result, "start_ms", job.startMs);
safeJsonPut(result, "end_ms", job.endMs);
safeJsonPut(result, "start_utc", msToUtcIso(job.startMs));
safeJsonPut(result, "end_utc", msToUtcIso(job.endMs));
safeJsonPut(result, "duration_ms", (job.endMs - job.startMs));
safeJsonPut(result, "duration_s", (job.endMs - job.startMs) / 1000.0);

// ✅ START / END totals
safeJsonPut(result, "gross_total_start", grossStartU);
safeJsonPut(result, "net_total_start", netStartU);
safeJsonPut(result, "gross_total_end", grossEndU);
safeJsonPut(result, "net_total_end", netEndU);

// Backward compat: keep existing keys as END
safeJsonPut(result, "gross_total", grossEndU);
safeJsonPut(result, "net_total", netEndU);

// ✅ DELTA totals
safeJsonPut(result, "gross_delta", grossDeltaU);
safeJsonPut(result, "net_delta", netDeltaU);

safeJsonPut(result, "inventory_written", JSONObject.NULL);
safeJsonPut(result, "host_printed", false); // ✅ false = pas encore imprimé par FieldService
safeJsonPut(result, "ticket_ready_to_print", true); // ✅ signal pour FieldService

// ✅ FieldService printing info
safeJsonPut(result, "fs_action_required", "PRINT_TICKET");
// ✅ Additionner le cumul logiciel (segments livrés avant chaque reset diagnostic
// suite à un retour d'air/bit 0x0040) au delta du dernier segment — sinon
// chaque reset ferait perdre le volume déjà livré dans les segments précédents.
double fsNetL   = (netDeltaU / scale) + cumulativeCorrectedNetL;
double fsGrossL = (grossDeltaU / scale) + cumulativeCorrectedGrossL;
safeJsonPut(result, "fs_net_l",   fsNetL);
safeJsonPut(result, "fs_gross_l", fsGrossL);
if (pulserResetCount > 0) {
    safeJsonPut(result, "pulser_reset_count", pulserResetCount);
    safeJsonPut(result, "cumulative_corrected_net_l", cumulativeCorrectedNetL);
    safeJsonPut(result, "cumulative_corrected_gross_l", cumulativeCorrectedGrossL);
    emitLog("[TICKET-FINAL] " + pulserResetCount + " activation(s) gun — cumul corrigé net="
        + cumulativeCorrectedNetL + " gross=" + cumulativeCorrectedGrossL
        + " + dernier segment net=" + (netDeltaU / scale) + " gross=" + (grossDeltaU / scale)
        + " = total net=" + fsNetL + " gross=" + fsGrossL);
}

// ✅ Litres
safeJsonPut(result, "gross_total_start_l", grossStartU / scale);
safeJsonPut(result, "net_total_start_l", netStartU / scale);
safeJsonPut(result, "gross_total_end_l", grossEndU / scale);
safeJsonPut(result, "net_total_end_l", netEndU / scale);

// Backward compat: keep existing keys as END
safeJsonPut(result, "gross_total_l", grossEndU / scale);
safeJsonPut(result, "net_total_l", netEndU / scale);

safeJsonPut(result, "gross_delta_l", grossDeltaU / scale);
safeJsonPut(result, "net_delta_l", netDeltaU / scale);

                // =========================
                // DISPLAY (final register tick - UI truth)
                // =========================
                safeJsonPut(result, "display_tick_ms",  job.displayTickMs);
                safeJsonPut(result, "display_tick_seq", job.displayTickSeq);
                safeJsonPut(result, "display_gross_end_raw", job.displayGrossRaw);
                safeJsonPut(result, "display_net_end_raw",   job.displayNetRaw);
                safeJsonPut(result, "display_gross_end_l", job.displayGrossL);
                safeJsonPut(result, "display_net_end_l",   job.displayNetL);


safeJsonPut(data, "state_job", "DONE");
                safeJsonPut(data, "armed", 0);
                safeJsonPut(data, "state", DeliveryState.CONNECTED.name());
                safeJsonPut(data, "live_status", "LIVE: CONNECTED - Ready");
                safeJsonPut(data, "available_actions", new JSONArray());
                safeJsonPut(data, "result", result);

                // SQLite
                DeliveryLogStore store = this.logStore;
                if (store != null && job.serialId != null && !job.serialId.isEmpty() && job.ticketNo != null && !job.ticketNo.isEmpty()) {
                    store.upsertSummaryAsync(job.serialId, job.ticketNo, job.saleNo, "DONE", DeliveryLogStore.SOURCE_API, jobId, result.toString(), null);
                    store.updateSummaryTimesAsync(
                            job.serialId, job.ticketNo,
                            job.startMs, job.endMs,
                            msToUtcIso(job.startMs), msToUtcIso(job.endMs),
                            (job.endMs - job.startMs)
                    );
                    if (job.attemptId > 0) {
                        store.addEventAsync(job.attemptId, DeliveryLogStore.LEVEL_INFO, "DONE", "Delivery completed", result.toString());
                        store.closeAttemptAsync(job.attemptId, "DONE", result.toString(), null);
                    }
                }

                job.lastOkData = safeJsonCopy(data);
                job.lastOkMsg = "Job: 1 - DONE";
                job.nextAllowedReadMs = now + API_JOB_MIN_POLL_MS;
                return ApiResult.ok("Job: 1 - DONE", data);
            }

            // RUNNING (normal)
            job.state = "RUNNING";
            safeJsonPut(data, "state_job", "RUNNING");
            safeJsonPut(data, "armed", 0);
            safeJsonPut(data, "state", state.name());

            boolean presetReached = (netL >= (job.presetNetL_applied - tol));
            if (flowOffConfirmed && !presetReached) {
                safeJsonPut(data, "needs_action", "PROMPT_CONTINUE_OR_TERMINATE");
            }

            JSONArray a = new JSONArray();
            a.put("CONTINUER");
            a.put("TERMINER");
            safeJsonPut(data, "available_actions", a);

            if (pauseActive && "WAIT_FLOW_ON".equals(pauseReason)) {
                safeJsonPut(data, "live_status", "LIVE: RUNNING_FLOWING (Flow OFF - waiting progression)");
            } else if (pauseActive && "FLOW_OFF_CONFIRMING".equals(pauseReason)) {
                safeJsonPut(data, "live_status", "LIVE: RUNNING_FLOWING (FLOW OFF - confirming...)");
            } else if (pauseActive && "FLOW_OFF_CONFIRMED".equals(pauseReason)) {
                safeJsonPut(data, "live_status", presetReached
                        ? "LIVE: RUNNING_PAUSED (FLOW OFF confirmed)"
                        : "LIVE: RUNNING_PAUSED (FLOW OFF confirmed - preset not reached)");
            } else if (state == DeliveryState.RUNNING_FLOWING || state == DeliveryState.RUNNING_PAUSED) {
                safeJsonPut(data, "live_status", "LIVE: RUNNING_FLOWING");
            } else {
                // ✅ CORRIGÉ (28 août 2026, demande Paul — "j'ai ticket
                // connu, je suis selon le registre en running_flowing,
                // pas de sens... j'ai encore le bouton terminer qui
                // flash") — trouvé : ce bloc ("RUNNING (normal)")
                // supposait implicitement TOUJOURS être en flux actif —
                // aucune vérification de l'état réel avant de produire
                // "LIVE: RUNNING_FLOWING" par défaut. Confirmé par log
                // réel : state="CONNECTED" (fin de livraison, preset
                // atteint) mais live_status affichait quand même "LIVE:
                // RUNNING_FLOWING" — signal contradictoire dans la même
                // réponse, causant le clignotement du bouton Terminer
                // (deux informations opposées reçues côte à côte).
                // Reflète maintenant le vrai état si ce n'est réellement
                // ni un flux actif ni une pause connue.
                safeJsonPut(data, "live_status", "LIVE: " + state.name());
            }

            job.lastOkData = safeJsonCopy(data);
            job.lastOkMsg = "Job: 1 - RUNNING";
            job.nextAllowedReadMs = now + API_JOB_MIN_POLL_MS;
            return ApiResult.ok("Job: 1 - RUNNING", data);

        } catch (Exception e) {
            DeliveryLogStore store = this.logStore;
            if (store != null && job.attemptId > 0) {
                store.addEventAsync(job.attemptId, DeliveryLogStore.LEVEL_WARN, "JOBGET_READ_FAIL", safeMsg(e), null);
            }
            if (job.lastOkData != null) {
                JSONObject data = safeJsonCopy(job.lastOkData);
                if (data == null) data = new JSONObject();
                safeJsonPut(data, "stale", true);
                safeJsonPut(data, "stale_reason", "READ_FAIL");
                safeJsonPut(data, "next_poll_ms", API_JOB_BACKOFF_ON_FAIL_MS);
                job.nextAllowedReadMs = now + API_JOB_BACKOFF_ON_FAIL_MS;

                // tick snapshot even on fail
                try {
                    JSONObject tick = buildTickJsonSnapshot();
                    safeJsonPut(data, "tick", tick);
                } catch (Exception ignored) {}

                return ApiResult.ok(job.lastOkMsg != null ? job.lastOkMsg : "Job: 1 - RUNNING", data);
            }
            JSONObject d = new JSONObject();
            safeJsonPut(d, "detail", (e.getMessage() != null) ? e.getMessage() : "");
            tagErrorLevel(d, "LCP", "api_deliveryJobGet", e);
            return ApiResult.fail("Job: 0 - Read error", "JOB_READ_FAIL", d);
        }
    }

    // ------------------------------------
    // helpers
    // ------------------------------------

// =========================================================
// ✅ Media helper (usb/bt)
// =========================================================
/** Permet à la façade de fixer le média actif (usb/bt). */
public void setActiveMedia(String media) {
    try {
        if (media == null) return;
        String m = media.trim().toLowerCase(Locale.ROOT);
        if (m.isEmpty()) return;
        activeMedia = m;
    } catch (Exception ignored) {}
}

/** Déduit le média du transport si non fixé explicitement. */
private String resolveActiveMedia() {
    try {
        String m = activeMedia;
        if (m != null && !m.trim().isEmpty()) return m.trim().toLowerCase(Locale.ROOT);
    } catch (Exception ignored) {}
    try {
        String k = (link != null) ? link.getTransportKey() : null;
        if (k != null) {
            String u = k.trim().toUpperCase(Locale.ROOT);
            if (u.startsWith("BT") || u.contains("BT:")) return "bt";
            if (u.startsWith("USB") || u.contains("USB")) return "usb";
        }
    } catch (Exception ignored) {}
    return "usb";
}
    private static String safeMsg(Exception e) {
        if (e == null) return "";
        String m = e.getMessage();
        return (m == null) ? e.getClass().getSimpleName() : m;
    }


 // ===== Auto close delivery on FSM end (write in SQLite) =====
 private void onDeliveryFinishedIfNeeded(String reason) {
     if (!deliveryInProgress) return;
     // ✅ AJOUTÉ (28 août 2026, demande Paul — "le _ est le 128") —
     // consomme le drapeau ici, au tout début. Si cette transition vient
     // d'une annulation explicite (forceEndSync), on saute ENTIÈREMENT ce
     // traitement — proceedWithAnnulation() (côté RegisterTabFragment)
     // gère déjà complètement ce cas (BD locale, JSON, sync, patch). Sans
     // ce saut, les deux tournaient en parallèle sur le même événement,
     // causant la double écriture (une ANNULATION correcte, une ORIGINAL
     // avec ticket_no corrompu "—" — confirmé dans les JSON de backup)
     // déjà diagnostiquée. Ne consomme QUE pour "FSM" (la transition
     // d'état générique) — "END" (déclenché depuis initialize(), un
     // filet de sécurité après crash) garde son propre comportement
     // inchangé — il sert un but différent (récupération, pas une vraie
     // transition en direct).
     if ("FSM".equals(reason) && dernierArretEstAnnulation) {
         dernierArretEstAnnulation = false;
         deliveryInProgress = false;
         emitLog("[CANCEL] onDeliveryFinishedIfNeeded(FSM) sauté — annulation déjà gérée par proceedWithAnnulation()");
         return;
     }
     deliveryInProgress = false;
     final long endMs = System.currentTimeMillis();
     final long startMs = (deliveryStartMs > 0L) ? deliveryStartMs : 0L;
     deliveryStartMs = 0L;

     // ✅ Sauvegarder net/gross/ticket au moment exact de la fin de livraison
     // Utilisé par RegisterTabFragment pour le poll de détection fuite vanne (seuil 0.5L)
     try {
         LastTick snapEnd = lastTick;
         if (snapEnd != null) {
             netAtDeliveryEnd   = snapEnd.net;
             grossAtDeliveryEnd = snapEnd.gross;
         }
     } catch (Exception ignored) {}

     try {
         DeliveryLogStore store = this.logStore;
         if (store == null) return;

         String serialId = null;
         String ticketNo = null;
         String saleNo = null;
         try { serialId = decodeAzString(lcpGetField(FIELD_SERIAL_ID)); } catch (Exception ignored) {}
         try { ticketNo = readTicketNo23Uncached(); } catch (Exception ignored) {}
         try { ticketNoAtEnd = ticketNo; } catch (Exception ignored) {} // ✅ mémoriser pour alerte fuite
         try { saleNo = readSaleNo22(); } catch (Exception ignored) {}

         // ✅ AJOUTÉ (27 août 2026, demande Paul — "il ne s'ajuste pas à la
         // fin de la livraison dans le tab, il faut que je supprime le tab
         // pour voir le changement") — trouvé, confirmé : le tick rapide
         // (celui qui tourne pendant RUNNING_FLOWING) ne lit JAMAIS le
         // ticket, et s'arrête complètement dès que la livraison se
         // termine. Rien ne relit le ticket automatiquement après —
         // exactement pourquoi il fallait supprimer le tab. On avertit
         // maintenant le tab ici, avec la vraie valeur fraîche (héritant
         // déjà du repli ticket→sale_no via readTicketNo23Uncached, pas la
         // version cache), pour que l'affichage se mette à jour tout seul.
         try {
             if (listener != null && ticketNo != null && !ticketNo.trim().isEmpty()) {
                 String uidFinDeLivraison = null;
                 String n = lastNumeroLivraison;
                 if (n != null && !n.trim().isEmpty()) {
                     uidFinDeLivraison = n.trim() + "-" + ticketNo.trim();
                 }
                 listener.onTicketInfo(ticketNo, uidFinDeLivraison);
             }
         } catch (Exception ignored) {}

         if (serialId == null || serialId.trim().isEmpty()) serialId = "__UNKNOWN__";
         if (ticketNo == null || ticketNo.trim().isEmpty()) ticketNo = "TICKET-UNKNOWN";

         JSONObject result = new JSONObject();
         safeJsonPut(result, "event_type", "DELIVERY_DONE");
         safeJsonPut(result, "reason", (reason == null) ? "" : reason);
         safeJsonPut(result, "media", resolveActiveMedia());
         safeJsonPut(result, "transport_key", (link != null) ? link.getTransportKey() : JSONObject.NULL);
         safeJsonPut(result, "serial_id", serialId);
         safeJsonPut(result, "ticket_no", ticketNo);
         safeJsonPut(result, "sale_no", (saleNo == null || saleNo.trim().isEmpty()) ? JSONObject.NULL : saleNo);
         safeJsonPut(result, "start_ms", (startMs > 0L) ? startMs : JSONObject.NULL);
         safeJsonPut(result, "end_ms", endMs);
         safeJsonPut(result, "duration_ms", (startMs > 0L) ? Math.max(0L, endMs - startMs) : JSONObject.NULL);
         if (startMs > 0L) safeJsonPut(result, "start_utc", msToUtcIso(startMs));
         safeJsonPut(result, "end_utc", msToUtcIso(endMs));

         // Summary: clé métier (serial_id, ticket_no)
         store.upsertSummaryAsync(serialId, ticketNo, saleNo, "DELIVERY_DONE", DeliveryLogStore.SOURCE_UI,
                 null, result.toString(), null);

         // Times: si helper disponible (déjà utilisé côté API JobGet)
         try {
             if (startMs > 0L) {
                 store.updateSummaryTimesAsync(serialId, ticketNo,
                         startMs, endMs,
                         msToUtcIso(startMs), msToUtcIso(endMs),
                         Math.max(0L, endMs - startMs));
             }
         } catch (Exception ignored) {}

         // Attempt: on crée une attempt et on la ferme immédiatement (trace livraison)
         store.openAttemptAsync(serialId, ticketNo, DeliveryLogStore.SOURCE_UI, null, attemptId -> {
             try { currentDeliveryAttemptId = attemptId; } catch (Exception ignored) {}
             try {
                 store.addEventAsync(attemptId, DeliveryLogStore.LEVEL_INFO,
                         "DELIVERY_DONE", "Delivery finished", result.toString());
                 store.closeAttemptAsync(attemptId, "DONE", result.toString(), null);
             } catch (Exception ignored) {}
         });

         // ✅ (ajouté 3 août 2026) — déclenchement GARANTI du backup/push automatique,
         // peu importe si btnRetourWO existe ou est cliqué. Voir Listener.onDeliveryFinished.
         try {
             final String fSerialId = serialId;
             final String fTicketNo = ticketNo;
             final String fSaleNo = saleNo;
             final double fNetL = netAtDeliveryEnd;
             final double fGrossL = grossAtDeliveryEnd;
             if (listener != null) listener.onDeliveryFinished(fSerialId, fTicketNo, fSaleNo, fNetL, fGrossL);
         } catch (Exception ignored) {}

     } catch (Exception e) {
         // ✅ FIX (4 août 2026, demande Paul) — LE point le plus critique de tout
         // le fichier : c'était le catch englobant de la méthode ENTIÈRE qui
         // déclenche le backup/push automatique (fix 3 août). Un échec ici,
         // avant même d'atteindre listener.onDeliveryFinished(), signifiait
         // AUCUNE trace nulle part — exactement le mécanisme qui a rendu le
         // ticket 10909 indiagnosticable avant sa correction.
         com.pa.lcr.lcp.log.LogBus.err(
             (link != null) ? (link.getHostAddr() & 0xFF) : -1,
             "DeliveryController.onDeliveryFinishedIfNeeded[" + reason + "]", e);
     } finally {
         currentDeliveryAttemptId = null;
     }
 }
}
