package com.pa.lcrdemo;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Intent;
import android.net.Uri;

import androidx.fragment.app.Fragment;

import com.pa.lcr.lcp.MultiRegisterApiFacadeImpl;
import com.pa.lcr.lcp.storage.ActiveDeliveryStore;
import com.pa.lcr.lcp.storage.DeliveryLogStore;
import com.pa.lcr.lcp.transport.MediaTransportManager;
import com.pa.lcr.lcp.transport.TransportIo;
import com.pa.lcrdemo.auth.MsalTokenProvider;
import com.pa.lcrdemo.dataverse.WorkOrderUpdater;
import com.pa.lcrdemo.dataverse.DeliveryResultQueueDb;

import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.UUID;
import java.util.concurrent.ExecutorService;

/**
 * D eepLinkHandler — gestion complète du flux deep link Field Service ↔ APK.
 *
 * Responsabilités :
 *  - handleDeepLink()          : parse et route le deep link entrant
 *  - connectBtByMacAndOpenTab(): connexion BT + oneshot/start
 *  - pollJobUntilDone()        : poll état livraison → DONE
 *  - onDeliveryEnded()         : fin de livraison → retournerFieldService
 *  - retournerFieldService()   : construit l'URL retour et lance Field Service
 *
 * Logging dans DeliveryLogStore :
 *  - upsertSummaryAsync → openAttemptAsync → addEventAsync → closeAttemptAsync
 */
public class DeepLinkHandler {


    /**
     * Après 5 échecs de job/continue : si l'état réel du job est RUNNING_FLOWING/RUNNING_PAUSED, la livraison tourne déjà
     * (la liaison est revenue entre-temps, ex. reprise après perte de liaison) — l'échec n'en est pas un.
     */
    private boolean registreDejaEnLivraisonApresEchec(String jobId, String origine) {
        try {
            MultiRegisterApiFacadeImpl f = new MultiRegisterApiFacadeImpl(activity);
            com.pa.lcr.lcp.ApiResult r = f.api_deliveryJobGet(jobId);
            String st = (r != null && r.data != null) ? r.data.optString("state", "") : "";
            boolean enLivraison = "RUNNING_FLOWING".equals(st) || "RUNNING_PAUSED".equals(st);
            if (enLivraison) {
                try { com.pa.lcr.lcp.log.LogBus.api(0, "[CONTINUE-IGNORÉ] " + origine + " : état réel=" + st
                    + " — livraison déjà en cours, aucun message d'échec ni écriture d'erreur"); } catch (Exception ignored) {}
            }
            return enLivraison;
        } catch (Exception e) {
            return false;
        }
    }

    private static final String TAG = "LCRDEMO_DEEPLINK";
    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    private static final String FS_FORM_URL =
        "https://dev-filgo-sonic.crm3.dynamics.com/WebResources/filgo_lcr_form";

    // ✅ AJOUTÉ (20 oct 2026) — nombre de questions posées au chauffeur (Bon déjà complété / Preset déjà
    // atteint) actuellement ouvertes : l'écran de diagnostic ne s'affiche jamais par-dessus (voir
    // RegisterConnectionHelper.quandChauffeurLibre).
    private static final java.util.concurrent.atomic.AtomicInteger DIALOGUES_CHAUFFEUR =
        new java.util.concurrent.atomic.AtomicInteger(0);
    public static boolean dialogueChauffeurOuvert() { return DIALOGUES_CHAUFFEUR.get() > 0; }
    private static void chauffeurOuvre() { DIALOGUES_CHAUFFEUR.incrementAndGet(); }
    private static void chauffeurFerme() { if (DIALOGUES_CHAUFFEUR.decrementAndGet() < 0) DIALOGUES_CHAUFFEUR.set(0); }

    private final MainActivity activity;
    private final DeliveryLogStore deliveryStore;
    private final ExecutorService btExec;

    // ✅ Contexte livraison courante — persisté pour onDeliveryEnded
    private volatile int    currentNode     = 0;
    private volatile String currentSerialId = "";

    public DeepLinkHandler(MainActivity activity,
                           DeliveryLogStore deliveryStore,
                           ExecutorService btExec) {
        this.activity      = activity;
        this.deliveryStore = deliveryStore;
        this.btExec        = btExec;
    }

    /**
     * ✅ FIX CRITIQUE (13 août 2026, demande Paul — crash réel confirmé dans
     * un vrai logcat : "FATAL EXCEPTION: main —
     * java.util.concurrent.RejectedExecutionException... rejected from
     * ThreadPoolExecutor@...[Terminated...]" à DeepLinkHandler.java:2189,
     * dans un callback MSAL onSuccess) — trouvé : MainActivity.onDestroy()
     * appelle btExec.shutdownNow() (correctif du 6 août pour une vraie fuite
     * de threads sur recréation d'Activity) — mais un callback asynchrone
     * MSAL (vrai appel réseau, peut prendre plusieurs secondes) peut encore
     * être EN VOL au moment où l'Activity se détruit (confirmé aujourd'hui :
     * recréation d'Activity fréquente en arrière-plan). Quand ce callback
     * revient et essaie safeExecute(), l'exécuteur est déjà fermé —
     * crash complet de l'app au lieu d'un échec silencieux et géré.
     * Enveloppe unique : tous les appels safeExecute() du fichier
     * passent maintenant par ici — capture RejectedExecutionException
     * spécifiquement, log un avertissement au lieu de planter, protège
     * automatiquement tout futur appel ajouté à ce fichier aussi.
     */
    private boolean safeExecute(Runnable task) {
        try {
            btExec.execute(task);
            return true;
        } catch (java.util.concurrent.RejectedExecutionException e) {
            android.util.Log.w(TAG, "safeExecute: btExec déjà fermé (Activity probablement recréée/détruite "
                + "pendant un appel asynchrone en vol) — tâche abandonnée proprement au lieu de planter l'app");
            return false;
        }
    }

    // =========================================================
    // Point d'entrée principal
    // =========================================================

    public void handleDeepLink(Intent intent) {
        if (intent == null) return;
        Uri data = intent.getData();
        if (data == null) return;
        if (!"lcrdemo".equals(data.getScheme())) return;

        dernierIntentDeepLink = intent;
        registreSubstitueDe = intent.getStringExtra("registre_substitue_de"); // null = deep link normal
        String host = data.getHost();
        android.util.Log.i(TAG, "Deep link reçu: " + data.toString());

        if ("ping".equals(host)) {
            android.util.Log.i(TAG, "Ping reçu — réponse OK");
            activity.toast("✅ LCR Deep Link OK — ping reçu");
            retournerFieldService("ping", "", "ok", null);
            return;
        }

        if ("livraison".equals(host)) {
            String woNum      = data.getQueryParameter("wonum");
            String woIdGuid   = data.getQueryParameter("woid") != null
                                ? data.getQueryParameter("woid") : "";
            String btMac      = sansPrefixeBt(data.getQueryParameter("btmac"));
            String serialId   = data.getQueryParameter("serialid");

            // 10 dec 2026 (demande Paul — un fichier SQLite par environnement) : l'environnement doit etre
            // connu AVANT le verrou PENDING ci-dessous, sinon il lirait la base de l'ancien environnement.
            String orgUrlTot = data.getQueryParameter("orgurl");
            if (orgUrlTot != null && !orgUrlTot.isEmpty()) {
                com.pa.lcrdemo.config.LcrConfig.applyFromOrgUrl(activity, orgUrlTot);
            }

            // ✅ AJOUTÉ (4 sept 2026, demande Paul — "s'il y a une
            // livraison pending tout est arrêté, cette partie doit être
            // réglée avant quoi que ce soit") — vrai verrou dur, ici, le
            // seul point où les 3 chemins convergent vraiment (deep link,
            // new C via lancerLivraisonDepuisTab, et la reprise via
            // lancerDepuisStore envoient tous un vrai Intent qui atterrit
            // ici). Si une livraison PENDING existe déjà pour un AUTRE WO
            // — refus complet, rien d'autre ne procède tant qu'elle n'est
            // pas réglée. Si c'est la MÊME livraison (celle qu'on essaie
            // justement de résoudre) — laissé passer normalement.
            try {
                com.pa.lcr.lcp.storage.ActiveDeliveryStore adsGate =
                    new com.pa.lcr.lcp.storage.ActiveDeliveryStore(activity);
                com.pa.lcr.lcp.storage.ActiveDeliveryStore.ActiveDelivery adGate = adsGate.load();
                if (adGate != null && "PENDING".equals(adGate.status)
                        && adGate.woNum != null && !adGate.woNum.equals(woNum)) {
                    // ✅ CORRIGÉ (18 sept 2026, demande Paul — "je n'ai
                    // aucun pending sur le registre cela est faut??????")
                    // — trouvé, confirmé par Paul : ce verrou peut se
                    // désynchroniser du vrai état du registre (ex. tab
                    // fermé sans jamais relancer après un mismatch — point
                    // resté ouvert depuis le tout début de cette session).
                    // Avant de refuser, vérifie maintenant le VRAI état
                    // du registre pour ce node/série précis — si le
                    // registre confirme lui-même qu'aucun ticket
                    // n'attend et qu'aucune livraison n'est active, le
                    // verrou local est prouvé périmé : on le nettoie et
                    // on laisse le nouveau deep link procéder normalement.
                    // S'il montre vraiment quelque chose (ou si la
                    // vérification échoue), on garde le refus tel quel —
                    // jamais d'abandon silencieux d'une vraie livraison.
                    boolean verrouPerime = false;
                    try {
                        // ✅ CORRIGÉ (18 sept 2026, même demande — confirmé
                        // par log réel : ActiveDelivery{...mac= node=250
                        // serial=16466294...} — le mac était VIDE, cette
                        // entrée PENDING ayant été sauvegardée avant que le
                        // transport soit connu. Sans mac, impossible
                        // d'appeler getController(transportKey, node)
                        // directement — retombe sur listKnownRegisters()
                        // pour retrouver le transport via #série+node à la
                        // place, déjà exposé pour ce même genre de
                        // rattrapage ailleurs dans le code.
                        String macPourVerif = (adGate.mac != null && !adGate.mac.trim().isEmpty())
                            ? adGate.mac.trim() : null;
                        if (macPourVerif == null && adGate.serialId != null && !adGate.serialId.trim().isEmpty()) {
                            for (String[] reg : com.pa.lcr.lcp.RegisterSessionManager.get(activity).listKnownRegisters()) {
                                if (reg.length >= 3 && String.valueOf(adGate.node).equals(reg[0])
                                        && adGate.serialId.trim().equals(reg[1]) && !reg[2].isEmpty()) {
                                    macPourVerif = reg[2];
                                    break;
                                }
                            }
                        }
                        if (macPourVerif != null) {
                            com.pa.lcr.lcp.DeliveryController dcVerifGate =
                                com.pa.lcr.lcp.RegisterSessionManager.get(activity)
                                    .getController(macPourVerif, adGate.node);
                            if (dcVerifGate != null) {
                                int dcCodeGate = dcVerifGate.getLastDelCode();
                                boolean ticketPendingGate = (dcCodeGate & com.pa.lcr.lcp.LcpLink.DC_TICKET_PENDING) != 0;
                                boolean deliveryActiveGate = (dcCodeGate & com.pa.lcr.lcp.LcpLink.DC_DELIVERY_ACTIVE) != 0;
                                com.pa.lcr.lcp.DeliveryState etatGate = dcVerifGate.getState();
                                boolean enFluxGate = etatGate == com.pa.lcr.lcp.DeliveryState.RUNNING_FLOWING
                                    || etatGate == com.pa.lcr.lcp.DeliveryState.RUNNING_PAUSED;
                                if (!ticketPendingGate && !deliveryActiveGate && !enFluxGate) {
                                    verrouPerime = true;
                                    com.pa.lcr.lcp.log.LogBus.api(adGate.node, "[PENDING-VERROU] wo=" + adGate.woNum
                                        + " prouvé périmé par le registre (aucun ticket pending, "
                                        + "aucune livraison active, état=" + etatGate + ") — nettoyé, nouveau deep link wo=" + woNum + " autorisé");
                                    adsGate.clear();
                                }
                            }
                        }
                    } catch (Exception eVerifGate) {
                        android.util.Log.w(TAG, "handleDeepLink: vérif registre pour verrou PENDING ERR (non-bloquant, refus maintenu): " + eVerifGate.getMessage());
                    }
                    if (!verrouPerime) {
                        // ✅ CORRIGÉ (18 sept 2026, demande Paul — "j'ai
                        // besoin des interactions dans support... on
                        // donne #série qui n'existe pas sur la citerne
                        // ou camion, on veut le savoir") — ces messages
                        // n'allaient avant que dans logcat (invisible
                        // dans l'app) — jamais dans LogBus/Support.
                        // Remplacés par LogBus.api() pour être visibles.
                        com.pa.lcr.lcp.log.LogBus.api(adGate.node, "[PENDING-BLOQUANT] livraison en attente pour wo="
                            + adGate.woNum + " (demande actuelle wo=" + woNum + ") — ouverture directe du tab bloquant"
                            + " au lieu d'un refus muet, pour que le chauffeur puisse la terminer");
                        // ✅ CORRIGÉ (18 sept 2026, demande Paul — "cela ne
                        // doit en aucun cas l'empêcher d'entrer dans l'apk,
                        // il entre et on affiche ce qui arrive... je veux
                        // être capable de terminer celui qui bloque") —
                        // avant, ce refus faisait finish() immédiatement,
                        // renvoyant le chauffeur vers FieldService SANS
                        // jamais lui montrer quoi que ce soit — aucun moyen
                        // d'agir. Ouvre maintenant directement le tab du
                        // registre bloquant (même #série+node que la
                        // livraison PENDING) — le chauffeur voit l'état
                        // réel et peut la terminer par le chemin normal
                        // (bouton existant). onDeliveryEnded() efface déjà
                        // ActiveDeliveryStore à la vraie fin (ligne
                        // ~3133) — rien à ajouter pour ça. Le chauffeur
                        // revient ensuite par le chemin normal (FieldService
                        // → Lancer livraison) pour le nouveau WO.
                        try {
                            String macPourOuverture = (adGate.mac != null && !adGate.mac.trim().isEmpty())
                                ? adGate.mac.trim() : null;
                            if (macPourOuverture == null && adGate.serialId != null && !adGate.serialId.trim().isEmpty()) {
                                for (String[] reg : com.pa.lcr.lcp.RegisterSessionManager.get(activity).listKnownRegisters()) {
                                    if (reg.length >= 3 && String.valueOf(adGate.node).equals(reg[0])
                                            && adGate.serialId.trim().equals(reg[1]) && !reg[2].isEmpty()) {
                                        macPourOuverture = reg[2];
                                        break;
                                    }
                                }
                            }
                            if (macPourOuverture != null) {
                                activity.upsertRegisterTabFromScan(macPourOuverture, adGate.node, 255,
                                    adGate.serialId, true);
                                activity.toast("⚠️ Livraison en attente pour WO " + adGate.woNum
                                    + " — terminez-la avant de démarrer une nouvelle livraison.");
                                return;
                            } else {
                                // ✅ CORRIGÉ (18 sept 2026, même demande —
                                // "non tu le laisses arriver sur le tab par
                                // défaut avec aucune valeur") — trouvé :
                                // ma première version forçait Configure
                                // (showPage(2)) — pas ce que Paul voulait.
                                // Laisse simplement l'app arriver sur son
                                // écran par défaut (MAIN), sans rien
                                // présélectionner — le chauffeur reste
                                // libre d'aller lui-même valider/scanner
                                // via Configure s'il le juge nécessaire.
                                // Jamais de finish() dans ce cas non plus.
                                android.util.Log.w(TAG, "handleDeepLink: aucun transport connu pour le registre bloquant (serial="
                                    + adGate.serialId + " node=" + adGate.node + ") — entrée dans l'app, écran par défaut");
                                com.pa.lcr.lcp.log.LogBus.api(adGate.node, "[PENDING-BLOQUANT] #série=" + adGate.serialId
                                    + " node=" + adGate.node + " — connexion impossible ou registre non trouvé"
                                    + " (aucun transport connu pour cette combinaison #série+node) — wo bloquant=" + adGate.woNum);
                                activity.toast("⚠️ Livraison en attente pour WO " + adGate.woNum
                                    + " (#série " + adGate.serialId + ") — connexion impossible ou registre non trouvé. "
                                    + "Terminez cette livraison avant d'en démarrer une nouvelle.");
                                activity.showPage(0); // écran par défaut (MAIN)
                                return;
                            }
                        } catch (Exception eOuverture) {
                            android.util.Log.w(TAG, "handleDeepLink: ouverture tab bloquant ERR (non-bloquant): " + eOuverture.getMessage());
                            com.pa.lcr.lcp.log.LogBus.api(adGate.node, "[PENDING-BLOQUANT] ERR ouverture tab bloquant — "
                                + eOuverture.getMessage());
                            activity.toast("⚠️ Livraison en attente pour WO " + adGate.woNum
                                + " — connexion impossible ou registre non trouvé. Terminez-la avant d'en démarrer une nouvelle.");
                            activity.showPage(0); // écran par défaut (MAIN)
                            return;
                        }
                    }
                }
            } catch (Exception eGate) {
                android.util.Log.w(TAG, "handleDeepLink: erreur vérif PENDING — " + eGate.getMessage());
            }
            String produit    = data.getQueryParameter("produit");
            String presetStr  = data.getQueryParameter("preset");
            String lcrnodeStr = data.getQueryParameter("lcrnode");
            String orgUrl     = data.getQueryParameter("orgurl"); // ✅ env auto-detect
            // ✅ N-Port TCP — Field Service peut fournir directement l'IP:port du
            // N-Port, exactement comme "btmac" pour le Bluetooth. Si fourni,
            // connexion directe déterministe (pas de scan réseau nécessaire).
            String nportIp     = data.getQueryParameter("nportip");
            String nportPortStr = data.getQueryParameter("nportport");
            // ✅ AJOUTÉ (9 oct 2026, demande Paul) — GUID Field Service du stop et du
            // produit (stopid / productid). Simplement TRANSPORTÉS avec la livraison,
            // exactement comme woid : aucune logique ne dépend d'eux, vides si absents.
            // Lus ICI, après le verrou PENDING — un lien refusé n'écrase donc rien.
            String stopId    = nettoyerGuidDeepLink(data.getQueryParameter("stopid"));
            String productId = nettoyerGuidDeepLink(data.getQueryParameter("productid"));
            // ✅ AJOUTÉ (6 nov 2026, demande Paul — "la description viendra du deeplink", affichage
            // seulement) — description du produit FieldService pour l'écran simplifié chauffeur.
            // Gardée en mémoire seulement (jamais en base ni en JSON) ; absente = vide = rien affiché.
            // Lue ici, après le verrou PENDING : un lien refusé n'écrase donc rien.
            SimplifiedUiState.setFsProduitDesc(woNum,
                    data.getQueryParameter(SimplifiedConfig.DEEPLINK_PARAM_PRODUIT_DESC));
            SimplifiedUiState.setProduitDemande(woNum, produit); // ✅ 17 nov 2026 — comparaison produit demandé vs registre (écran simplifié)

            // ✅ Configurer l'environnement selon l'URL Dataverse reçue de FSM
            // Un seul APK pour DEV / QA / STAGING / PROD
            if (orgUrl != null && !orgUrl.isEmpty()) {
                com.pa.lcrdemo.config.LcrConfig.applyFromOrgUrl(activity, orgUrl);
                android.util.Log.i(TAG, "Env détecté depuis orgurl: " + orgUrl
                    + " → " + com.pa.lcrdemo.config.LcrConfig.getEnvironmentName(activity));
            }

            Integer lcrnode = null;
            try { if (lcrnodeStr != null) lcrnode = Integer.parseInt(lcrnodeStr); }
            catch (Exception ignored) {}

            Integer nportPort = null;
            try { if (nportPortStr != null) nportPort = Integer.parseInt(nportPortStr); }
            catch (Exception ignored) {}

            android.util.Log.i(TAG,
                "Livraison — WO=" + woNum + " BT=" + btMac +
                " serial=" + serialId + " node=" + lcrnode +
                " nportIp=" + nportIp + " nportPort=" + nportPort +
                " produit=" + produit + " preset=" + presetStr);
            com.pa.lcr.lcp.log.LogBus.api(lcrnode != null ? lcrnode : 250,
                "[DEEP-LINK] stopid=" + (stopId.isEmpty() ? "(vide)" : stopId)
                + " productid=" + (productId.isEmpty() ? "(vide)" : productId));

            // ❌ RETIRÉ (2 sept 2026, demande Paul — "ben caliss pourquoi ton
            // correctif a eu un impact direct... j'entre pas sur filgo-registre")
            // — confirmé par log réel (nouveau_7.txt) : ce garde-fou était la
            // VRAIE CAUSE d'une boucle infernale, pas sa solution. Refus ->
            // retournerFieldService() -> finish() -> FieldService renvoie
            // immédiatement un nouveau deep link -> refus à nouveau -> boucle
            // sans fin, empêchant TOUTE entrée dans l'app tant que la fenêtre
            // de 60s n'était pas écoulée. La vraie cause du hijacking original
            // (Intent jamais consommé dans onCreate()/onNewIntent()) est déjà
            // corrigée séparément - ce filet de sécurité causait plus de tort
            // que de bien et a été retiré.

            final String fWoNum    = woNum;
            final String fSerialId = serialId != null ? serialId : "";
            logDeliveryStart(fSerialId, fWoNum, btMac, lcrnode, produit, presetStr);

            // ✅ Persister le contexte livraison pour onDeliveryEnded
            currentSerialId = fSerialId;

            // ✅ Sauvegarder PENDING dès réception — avant connexion BT
            // Le tab peut lire ces infos même si la livraison n'est pas encore démarrée
            try {
                int iProduit = 1;
                double dPreset = 0.0;
                boolean produitEstNumerique3 = false;
                try { iProduit = Integer.parseInt(produit); produitEstNumerique3 = true; } catch (Exception ignored) {}
                if (!produitEstNumerique3 && produit != null && !produit.trim().isEmpty()) {
                    try {
                        com.pa.lcr.lcp.storage.RegisterProductStore prodStoreArm4 =
                            new com.pa.lcr.lcp.storage.RegisterProductStore(activity);
                        com.pa.lcr.lcp.storage.RegisterProductStore.Row rowParNom3 =
                            prodStoreArm4.findByName(fSerialId, produit.trim());
                        if (rowParNom3 != null) iProduit = rowParNom3.noteIdx;
                    } catch (Exception ignored) {}
                }
                try { dPreset = Double.parseDouble(presetStr); } catch (Exception ignored) {}
                new ActiveDeliveryStore(activity).save(
                    woNum, woIdGuid, "", // jobId vide — pas encore démarré
                    btMac != null ? btMac : "",
                    lcrnode != null ? lcrnode : 250,
                    fSerialId, iProduit, dPreset, "PENDING", stopId, productId);
            } catch (Exception e) {
                // ✅ FIX (4 août 2026, demande Paul) — si cette sauvegarde échoue,
                // le flux "reprendre une livraison en attente" (RegisterTabFragment
                // .checkPendingDeliveryForThisRegister → bouton "Lancer la
                // livraison") n'a plus rien à lire — silencieusement aveugle sans
                // ce log.
                com.pa.lcr.lcp.log.LogBus.err(
                    lcrnode != null ? lcrnode : 250, "DeepLinkHandler.ActiveDeliveryStore.save", e);
            }

            // ✅ Vérifier si une livraison est déjà en cours
            try {
                ActiveDeliveryStore ads = new ActiveDeliveryStore(activity);
                ActiveDeliveryStore.ActiveDelivery active = ads.load();
                if (active != null && active.jobId != null && !active.jobId.isEmpty()) {
                    if (woNum != null && woNum.equals(active.woNum)) {
                        // Même WO — reprendre le poll sans toucher au registre
                        android.util.Log.i(TAG, "Reprise poll — même WO jobId=" + active.jobId);
                        activity.toast("↩️ Reprise livraison — " + woNum);
                        int resumeNode = active.node > 0 ? active.node : (lcrnode != null ? lcrnode : 250);
                        String resumeMac = (active.mac != null && !active.mac.isEmpty())
                            ? active.mac : btMac;
                        pollJobUntilDone(active.jobId, resumeNode, woNum, woIdGuid,
                            fSerialId, resumeMac);
                        return;
                    } else {
                        // WO différent — bloquer et alerter l'opérateur, SANS
                        // toucher à la livraison en cours (elle continue
                        // normalement, le livreur ne doit rien remarquer de
                        // ce refus sur le registre lui-même).
                        android.util.Log.w(TAG, "Livraison en cours: " + active.woNum
                            + " — impossible de démarrer " + woNum);
                        final String activeWo = active.woNum;
                        com.pa.lcr.lcp.log.LogBus.api(0, "[DEEPLINK] refusé — demande wo=" + woNum
                            + " pendant que wo=" + activeWo + " est en cours (pending)");
                        // ✅ AJOUTÉ (8 sept 2026, demande Paul — "on affiche
                        // dans l'écran que la demande du wo est refusée car
                        // il y a un pending sur tel wo") — trouvé : avant,
                        // seul un toast transitoire (quelques secondes,
                        // disparaît) avertissait — rien de persistant à
                        // l'écran pour que le livreur comprenne pourquoi le
                        // nouveau deep link n'a rien fait. Le tab affiche
                        // maintenant ce refus dans son statut live, visible
                        // tant que la livraison en cours n'est pas terminée.
                        final int fNodeRefus = active.node > 0 ? active.node : (lcrnode != null ? lcrnode : 250);
                        activity.runOnUiThread(() -> {
                            activity.toast("⚠️ Livraison " + activeWo
                                + " en cours — la demande pour " + woNum + " a été refusée");
                            try {
                                String transportKeyRefus = (active.mac != null && !active.mac.isEmpty())
                                    ? com.pa.lcr.lcp.transport.MediaTransportManager.btKey(active.mac) : null;
                                if (transportKeyRefus == null) return;
                                String mediaShortRefus = activity.mediaShortFromTransportKey(transportKeyRefus);
                                String tabKeyRefus = activity.tabKeyOf(mediaShortRefus, fNodeRefus, fSerialId);
                                Fragment fRefus = activity.getSupportFragmentManager()
                                    .findFragmentByTag("regtab_" + tabKeyRefus);
                                if (fRefus instanceof RegisterTabFragment) {
                                    ((RegisterTabFragment) fRefus).afficherDemandeRefuseePendantLivraisonEnCours(activeWo, woNum);
                                }
                            } catch (Exception ignoredRefusUi) {}
                        });
                        retournerFieldService(woNum, woIdGuid, "erreur_livraison_en_cours",
                            buildErrorJson("DELIVERY_IN_PROGRESS",
                                "Livraison " + activeWo + " en cours sur ce registre"));
                        return;
                    }
                }
            } catch (Exception ignored) {}

            activity.toast("📦 Livraison — " + woNum);
            int finalNode = (lcrnode != null ? lcrnode : 250);
            currentNode = finalNode;
            final int fNode = finalNode;
            final String fBtMac = btMac;
            final String fProduit = produit;
            final String fPresetStr = presetStr;
            final String fNportIp = nportIp;
            final int fNportPort = (nportPort != null ? nportPort : com.pa.lcr.lcp.api.WifiRegisterScanController.DEFAULT_RAW_PORT);

            // ✅ Résolution transport universel: USB / BT / TCP
            // Chercher d'abord un transport actif pour ce node/serial via RSM.
            // Si trouvé → utiliser directement. Si non → fallback BT si MAC fourni.
            safeExecute(() -> {
                try {
                    com.pa.lcr.lcp.RegisterSessionManager rsm =
                        com.pa.lcr.lcp.RegisterSessionManager.get(activity);

                    // ✅ FIX (UX) : retour visuel IMMÉDIAT dès l'entrée dans la
                    // résolution — avant, le seul "🔌 Connexion au registre..."
                    // n'apparaissait qu'APRÈS resolveOrCreateForNode() (qui peut
                    // sonder plusieurs transports en silence, ex: tentatives TCP
                    // qui échouent avant de basculer sur BT). Le chauffeur voyait
                    // "📦 Livraison" puis rien pendant un moment avant "connexion".
                    activity.runOnUiThread(() -> activity.toast("🔍 Recherche du registre..."));

                    if (fSerialId != null && !fSerialId.isEmpty()) {
                        rsm.bindExpectedSerial(fNode, fSerialId);
                    }

                    // ✅ Étape 0 (demandée) : AVANT de sonder quoi que ce soit,
                    // valider si le node+#série demandés sont déjà ce qui tourne
                    // sur le média ACTUELLEMENT ACTIF. Si oui → réutilisation
                    // immédiate, on saute complètement nportip/resolveOrCreateForNode
                    // /auto-connect — aucun autre transport n'est touché du tout.
                    // ✅ AJOUTÉ (14 oct 2026, demande Paul — "si on a un mac dans le deeplink
                    // aller chercher ce mac et rien d'autre") — MAC fournie = seul transport
                    // acceptable : BT:<cette MAC>. Tout autre média "actif" est ignoré.
                    final String btCibleDL = (fBtMac != null && !fBtMac.trim().isEmpty()) ? fBtMac.trim() : null;
                    final String btCleCible = (btCibleDL != null)
                        ? com.pa.lcr.lcp.transport.MediaTransportManager.btKey(btCibleDL) : null;
                    // ✅ AJOUTÉ (21 oct 2026, demande Paul — "quand nous devons appairer un BT car inexistant ou disparu,
                    // qu'on puisse le faire attendre le résultat, ensuite repartir comme si on arrivait du deeplink ...
                    // juste un processus qui confirme si le bt manque") — UN seul processus, avant tout le reste :
                    //   1) BT appairé ? (le deep link fournit MAC + #série + lcrnode)
                    //   2) sinon : appairer (PIN 0000), attendre la fin, puis attendre que le registre soit connecté
                    //      (par l'onglet/diagnostic) ou qu'aucune connexion ne soit plus en cours
                    //   3) repartir du DÉBUT du deep link (handleDeepLink), maintenant sur le chemin normal (BT appairé).
                    // Une seule relance par WO (120 s) pour ne jamais boucler. Si le diagnostic a lui-même réussi et
                    // relancé la livraison pendant l'attente, on ne relance pas en double.
                    if (btCibleDL != null) {
                        try {
                            BtAutoPairing.Resultat rPairDL = BtAutoPairing.assurerAppairage(
                                activity, fBtMac, fNode,
                                () -> activity.runOnUiThread(
                                    () -> activity.toast("🔗 Appairage du registre...")));
                            if (!rPairDL.ok) {
                                logError(fSerialId, woNum, "BT_PAIRING", rPairDL.raison);
                            } else if (!rPairDL.dejaAppaire && relanceApresAppairageAutorisee(woNum, woIdGuid)) {
                                try { com.pa.lcr.lcp.log.LogBus.api(fNode, "[BT-RECHERCHE] registre réappairé (" + fBtMac
                                    + ") — attente de la connexion puis relance du deep link depuis le début"); } catch (Exception ignoredLb) {}
                                activity.runOnUiThread(() -> activity.toast("✅ Registre réappairé — connexion en cours..."));
                                final long debutAttenteRel = System.currentTimeMillis();
                                final long finAttenteRel = debutAttenteRel + 60_000L;
                                long inactifDepuis = 0L;
                                while (System.currentTimeMillis() < finAttenteRel) {
                                    boolean effortEnCours = com.pa.lcrdemo.RegisterConnectionHelper.isDiagnosticEnCours()
                                        || MultiRegisterApiFacadeImpl.isConnectAutoEnCours();
                                    com.pa.lcr.lcp.DeliveryController dcRel = rsm.findLiveControllerByNodeAndSerial(fNode, fSerialId);
                                    boolean connecteRel = dcRel != null && dcRel.getState() == com.pa.lcr.lcp.DeliveryState.CONNECTED;
                                    if (effortEnCours) {
                                        inactifDepuis = 0L;
                                    } else {
                                        if (connecteRel) break;
                                        // rien ne se connecte (ex. jamais appairé avant) : 2 s de grâce, puis on relance
                                        // et la 2e passe fait la résolution/connexion normale.
                                        if (inactifDepuis == 0L) inactifDepuis = System.currentTimeMillis();
                                        else if (System.currentTimeMillis() - inactifDepuis >= 2000L) break;
                                    }
                                    try { Thread.sleep(300); } catch (Exception ignored) {}
                                }
                                if (com.pa.lcrdemo.RegisterConnectionHelper.getDiagnosticSuccesMs() >= debutAttenteRel) {
                                    try { com.pa.lcr.lcp.log.LogBus.api(fNode, "[BT-RECHERCHE] registre connecté par le diagnostic — "
                                        + "la reprise de la livraison est gérée par le diagnostic, pas de relance du deep link"); } catch (Exception ignoredLb) {}
                                    return;
                                }
                                try { com.pa.lcr.lcp.log.LogBus.api(fNode, "[BT-RECHERCHE] relance du deep link depuis le début (BT désormais appairé)"); } catch (Exception ignoredLb) {}
                                activity.runOnUiThread(() -> handleDeepLink(intent));
                                return;
                            }
                        } catch (Exception ePairDL) {
                            try { com.pa.lcr.lcp.log.LogBus.err(fNode, "DeepLinkHandler.appairageAvantDeepLink", ePairDL); } catch (Exception ignoredErr) {}
                        }
                    }
                    String activeMatch = activity.resolveIfActiveMatches(fNode, fSerialId);
                    if (activeMatch != null && btCleCible != null && !btCleCible.equalsIgnoreCase(activeMatch.trim())) {
                        try { com.pa.lcr.lcp.log.LogBus.api(fNode, "[BT-RECHERCHE] média actif " + activeMatch
                            + " ignoré — le deep link vise " + btCleCible + " et rien d'autre"); } catch (Exception ignoredLb) {}
                        activeMatch = null;
                    }
                    // ✅ AJOUTÉ (20 oct 2026, demande Paul — "il faut solidifier ça", BT désappairé alors que l'app
                    // croit le BT bon) : resolveIfActiveMatches() se fie à l'existence d'une session ("session
                    // survivante … probable recréation d'Activity"), pas à un lien vivant. Log du 20 oct 19:53 :
                    // registre désappairé → "média actif correspond déjà" → aucun appairage, aucune connexion par
                    // MAC → ~90 s de boucles de diagnostic / [BT-RECHERCHE] sur le mauvais appareil avant la
                    // reconnexion de secours. Si le deep link vise une MAC, on vérifie l'appairage AVANT ce raccourci
                    // (sans effet si déjà appairé). S'il a fallu réappairer, la session "active" est périmée : on
                    // l'ignore et on suit le chemin normal (même chemin que la livraison 354 : appairage → connexion).
                    if (activeMatch != null && btCibleDL != null) {
                        try {
                            BtAutoPairing.Resultat rPairActif = BtAutoPairing.assurerAppairage(
                                activity, fBtMac, fNode,
                                () -> activity.runOnUiThread(
                                    () -> activity.toast("🔗 Appairage du registre...")));
                            if (!rPairActif.ok) {
                                logError(fSerialId, woNum, "BT_PAIRING", rPairActif.raison);
                            } else if (!rPairActif.dejaAppaire) {
                                try { com.pa.lcr.lcp.log.LogBus.api(fNode, "[BT-RECHERCHE] média actif " + activeMatch
                                    + " ignoré — le registre n'était plus appairé, session périmée : connexion neuve"); } catch (Exception ignoredLb2) {}
                                activeMatch = null;
                            }
                        } catch (Exception ePairActif) {
                            try { com.pa.lcr.lcp.log.LogBus.err(fNode, "DeepLinkHandler.appairageMediaActif", ePairActif); } catch (Exception ignoredErr) {}
                        }
                    }
                    if (activeMatch != null) {
                        android.util.Log.i(TAG, "Deep link: média actif correspond déjà (" + activeMatch
                                + ") — aucune résolution/scan nécessaire");
                        lancerLivraison(activeMatch, fNode, fSerialId, woNum, woIdGuid, fProduit, fPresetStr, fBtMac);
                        return;
                    }

                    // ✅ N-Port fourni directement par Field Service (nportip/nportport)
                    // → connexion TCP déterministe AVANT toute résolution/scan.
                    // Node + #série restent liés dans tous les cas via bindExpectedSerial
                    // ci-dessus, peu importe si cette connexion directe réussit ou non
                    // (le fallback USB/BT/scan-auto plus bas prend le relais sinon).
                    //
                    // ✅ FIX : ne tenter le TCP QUE si cette livraison ne cible pas
                    // déjà explicitement du BT (fBtMac présent). Avant ce correctif,
                    // si Field Service incluait nportip par défaut/résiduel dans
                    // CHAQUE deep link (même pour des livraisons BT), un onglet TCP
                    // se créait systématiquement, peu importe le vrai média visé —
                    // un onglet ne doit exister QUE si un vrai registre est trouvé
                    // ET que ce registre est réellement celui visé par CETTE livraison.
                    boolean btIsTarget = fBtMac != null && !fBtMac.trim().isEmpty();
                    if (!btIsTarget && fNportIp != null && !fNportIp.trim().isEmpty()) {
                        try {
                            android.util.Log.i(TAG, "Deep link: N-Port fourni directement — "
                                + fNportIp + ":" + fNportPort + " node=" + fNode + " serial=" + fSerialId);
                            com.pa.lcr.lcp.api.WifiRegisterScanController tcpCtl =
                                new com.pa.lcr.lcp.api.WifiRegisterScanController(
                                    activity, activity.getMediaTransportManager());
                            com.pa.lcr.lcp.ApiResult rtcp = tcpCtl.connectManual(fNportIp.trim(), fNportPort);
                            android.util.Log.i(TAG, "Deep link: connexion N-Port directe → "
                                + (rtcp != null ? rtcp.msg : "null"));
                        } catch (Exception e) {
                            android.util.Log.w(TAG, "Deep link: connexion N-Port directe échouée: " + e.getMessage());
                            try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.nPortDirect", e); } catch (Exception ignored) {}
                        }
                    } else if (btIsTarget && fNportIp != null && !fNportIp.trim().isEmpty()) {
                        android.util.Log.i(TAG, "Deep link: nportip fourni mais btmac aussi présent — "
                            + "cette livraison cible BT, connexion TCP ignorée");
                    }

                    // ✅ ESSAI (13 oct 2026, demande Paul — "ça marche avec 0000
                    // automatiquement") — si cette livraison cible un BT (btmac
                    // fourni), s'assurer AVANT toute résolution que ce registre est
                    // appairé à la tablette. api_registerConnectAuto() (étape BT →
                    // api_btActivate()) ne parcourt que les appareils déjà appairés :
                    // sans ça, un registre jamais appairé n'est jamais essayé.
                    // MAC déjà appairée → aucun effet (chemin actuel inchangé).
                    // Échec → NON bloquant pendant l'essai : trace [APPAIRAGE] +
                    // message, puis le flux continue exactement comme avant.
                    if (btIsTarget) {
                        try {
                            BtAutoPairing.Resultat rPair = BtAutoPairing.assurerAppairage(
                                activity, fBtMac, fNode,
                                () -> activity.runOnUiThread(
                                    () -> activity.toast("🔗 Appairage du registre...")));
                            if (!rPair.ok) {
                                final String fRaisonPair = rPair.raison;
                                logError(fSerialId, woNum, "BT_PAIRING", fRaisonPair);
                                activity.runOnUiThread(() -> activity.toast(
                                    "⚠️ Appairage du registre impossible — " + fRaisonPair));
                            } else if (!rPair.dejaAppaire) {
                                activity.runOnUiThread(() -> activity.toast("✅ Registre appairé"));
                            }
                        } catch (Exception ePair) {
                            try { com.pa.lcr.lcp.log.LogBus.err(fNode, "DeepLinkHandler.appairage", ePair); }
                            catch (Exception ignored) {}
                        }
                    }

                    com.pa.lcr.lcp.DeliveryController dc = (btCleCible != null)
                        ? rsm.resolveOrCreateForNodeOnTransport(fNode, 255, btCleCible)
                        : rsm.resolveOrCreateForNode(fNode, 255);

                    if (dc != null) {
                        // ✅ Attendre que le DC soit CONNECTED (probeAndIdentify terminé)
                        // max 15s, 200ms par itération
                        activity.runOnUiThread(() -> activity.toast("🔌 Connexion au registre..."));
                        for (int w = 0; w < 75; w++) {
                            if (dc.getState() == com.pa.lcr.lcp.DeliveryState.CONNECTED) break;
                            // ✅ FIX (UX) : avant, silence total pendant jusqu'à 15s après
                            // le seul toast initial — "temps mort" perçu par le chauffeur,
                            // sans savoir si l'app est bloquée ou travaille encore.
                            // Retour visuel toutes les ~3s (15 x 200ms) pendant l'attente.
                            if (w > 0 && w % 15 == 0) {
                                final int fSec = (w * 200) / 1000;
                                activity.runOnUiThread(() -> activity.toast("🔌 Connexion au registre... (" + fSec + "s)"));
                            }
                            try { Thread.sleep(200); } catch (Exception ignored) {}
                        }
                        android.util.Log.i(TAG, "DC state avant lancerLivraison: " + dc.getState());
                        if (dc.getState() != com.pa.lcr.lcp.DeliveryState.CONNECTED) {
                            android.util.Log.w(TAG, "DC non prêt après 15s — état: " + dc.getState()
                                + " — tentative auto-connect");
                            // ✅ Tenter auto-connect (USB ou BT) avant d'abandonner
                            MultiRegisterApiFacadeImpl facadeRetry = new MultiRegisterApiFacadeImpl(activity);
                            com.pa.lcr.lcp.ApiResult ra2 = facadeRetry.api_registerConnectAuto(
                                fSerialId.isEmpty() ? null : fSerialId, fNode, btCibleDL);
                            try { com.pa.lcr.lcp.log.LogBus.api(fNode, "[BT-RECHERCHE] auto-connect (reprise) : code="
                                + (ra2 != null ? ra2.code : "null") + " msg=" + (ra2 != null ? ra2.msg : "null")); } catch (Exception ignoredLb) {}
                            if (ra2 != null && ra2.code == 1) {
                                com.pa.lcr.lcp.DeliveryController dc3 = (btCleCible != null)
                                    ? rsm.resolveOrCreateForNodeOnTransport(fNode, 255, btCleCible)
                                    : rsm.resolveOrCreateForNode(fNode, 255);
                                if (dc3 != null) {
                                    for (int w = 0; w < 75; w++) {
                                        if (dc3.getState() == com.pa.lcr.lcp.DeliveryState.CONNECTED) break;
                                        if (w > 0 && w % 15 == 0) {
                                            final int fSec2 = (w * 200) / 1000;
                                            activity.runOnUiThread(() -> activity.toast("🔌 Registre trouvé, connexion... (" + fSec2 + "s)"));
                                        }
                                        try { Thread.sleep(200); } catch (Exception ignored) {}
                                    }
                                    if (dc3.getState() == com.pa.lcr.lcp.DeliveryState.CONNECTED) {
                                        String foundKey3 = rsm.findTransportKeyForController(dc3);
                                        lancerLivraison(foundKey3 != null ? foundKey3 : "", fNode,
                                            fSerialId, woNum, woIdGuid, fProduit, fPresetStr, fBtMac);
                                        return;
                                    }
                                }
                            }
                            logError(fSerialId, woNum, "REGISTER_NOT_READY",
                                "DC non CONNECTED après 15s + retry auto-connect — état: " + dc.getState());
                            activity.runOnUiThread(() ->
                                activity.toast("⚠️ Registre non joignable — tentative de reconnexion..."));
                            // Lancer sur thread dédié — ne pas bloquer btExec
                            // diagnosticEnCours static garantit un seul diagnostic à la fois
                            new Thread(() -> new com.pa.lcrdemo.RegisterConnectionHelper(activity)
                                .lancerDiagnosticForce("", fNode, fSerialId, woNum,
                                    woIdGuid, fProduit, fPresetStr, fBtMac,
                                    DeepLinkHandler.this)).start();
                            return;
                        }
                        String foundKey = rsm.findTransportKeyForController(dc);
                        android.util.Log.i(TAG, "Transport trouvé pour node=" + fNode
                            + " transportKey=" + foundKey);
                        lancerLivraison(foundKey != null ? foundKey : "", fNode,
                            fSerialId, woNum, woIdGuid, fProduit, fPresetStr, fBtMac);
                    } else {
                        // Aucun transport actif — tenter auto-connect (USB / BT / TCP)
                        android.util.Log.i(TAG, "Aucun transport actif — tentative auto-connect node="
                            + fNode + " serial=" + fSerialId);
                        activity.runOnUiThread(() -> activity.toast("📡 Connexion au registre en cours..."));
                        MultiRegisterApiFacadeImpl facadeAuto = new MultiRegisterApiFacadeImpl(activity);
                        com.pa.lcr.lcp.ApiResult ra = facadeAuto.api_registerConnectAuto(
                            fSerialId.isEmpty() ? null : fSerialId, fNode, btCibleDL);
                        android.util.Log.i(TAG, "auto-connect: code=" + (ra != null ? ra.code : "null")
                            + " msg=" + (ra != null ? ra.msg : "null"));
                        // ✅ AJOUTÉ (14 oct 2026, demande Paul) — dans Support, plus seulement dans logcat :
                        // résultat de l'auto-connect et chemin qui en découle.
                        try { com.pa.lcr.lcp.log.LogBus.api(fNode, "[BT-RECHERCHE] auto-connect : code="
                            + (ra != null ? ra.code : "null") + " msg=" + (ra != null ? ra.msg : "null")
                            + ((ra == null || ra.code != 1)
                                ? (btCibleDL != null ? " — repli connexion BT directe sur " + btCibleDL : " — aucun repli (pas de MAC)")
                                : " — chemin normal")); } catch (Exception ignoredLb) {}

                        if (ra != null && ra.code == 1) {
                            // Auto-connect réussi — attendre DC CONNECTED
                            com.pa.lcr.lcp.DeliveryController dc2 = (btCleCible != null)
                                ? rsm.resolveOrCreateForNodeOnTransport(fNode, 255, btCleCible)
                                : rsm.resolveOrCreateForNode(fNode, 255);
                            if (dc2 != null) {
                                activity.runOnUiThread(() -> activity.toast("🔌 Connexion au registre..."));
                                for (int w = 0; w < 75; w++) {
                                    if (dc2.getState() == com.pa.lcr.lcp.DeliveryState.CONNECTED) break;
                                    if (w > 0 && w % 15 == 0) {
                                        final int fSec3 = (w * 200) / 1000;
                                        activity.runOnUiThread(() -> activity.toast("🔌 Connexion au registre... (" + fSec3 + "s)"));
                                    }
                                    try { Thread.sleep(200); } catch (Exception ignored) {}
                                }
                                if (dc2.getState() != com.pa.lcr.lcp.DeliveryState.CONNECTED) {
                                    android.util.Log.w(TAG, "DC2 non prêt après 15s — état: " + dc2.getState());
                                    logError(fSerialId, woNum, "REGISTER_NOT_READY",
                                        "DC2 non CONNECTED après 15s — état: " + dc2.getState());
                                    activity.runOnUiThread(() ->
                                        activity.toast("⚠️ Registre non joignable — tentative de reconnexion..."));
                                    new Thread(() -> new com.pa.lcrdemo.RegisterConnectionHelper(activity)
                                        .lancerDiagnosticForce("", fNode, fSerialId, woNum,
                                            woIdGuid, fProduit, fPresetStr, fBtMac,
                                            DeepLinkHandler.this)).start();
                                    return;
                                }
                            }
                            String foundKey2 = dc2 != null ? rsm.findTransportKeyForController(dc2) : null;
                            lancerLivraison(foundKey2 != null ? foundKey2 : "", fNode,
                                fSerialId, woNum, woIdGuid, fProduit, fPresetStr, fBtMac);
                        } else if (fBtMac != null && !fBtMac.trim().isEmpty()) {
                            // ✅ AJOUTÉ (20 oct 2026, demande Paul — "avant que le deep link parte il doit avoir le
                            // ok pour valider que le BT est connecté") — preuve logcat 20:23:51–59 : le registre
                            // venait d'être réappairé, l'onglet/diagnostic avaient DÉJÀ une connexion en cours
                            // (api_registerConnectAuto → "Connexion déjà en cours"), et le deep link a lancé en
                            // parallèle sa propre connexion directe vers le même appareil → erreur_bt + retour FS.
                            // Si une connexion est déjà en cours ailleurs (verrou connectAuto ou diagnostic), on
                            // ATTEND son résultat (60 s max) au lieu de se connecter en double.
                            final boolean diagAvant = com.pa.lcrdemo.RegisterConnectionHelper.isDiagnosticEnCours();
                            final boolean occupe = ra != null && "ERR_CONNECT_AUTO_BUSY".equals(ra.err);
                            if (diagAvant || occupe) {
                                try { com.pa.lcr.lcp.log.LogBus.api(fNode, "[BT-RECHERCHE] connexion déjà en cours ailleurs ("
                                    + (diagAvant ? "diagnostic" : "connect-auto") + ") — attente du résultat avant toute connexion directe"); } catch (Exception ignoredLb) {}
                                activity.runOnUiThread(() -> activity.toast("🔌 Connexion au registre en cours..."));
                                final long debutAttente = System.currentTimeMillis();
                                long finAttente = debutAttente + 60_000L;
                                while (System.currentTimeMillis() < finAttente
                                    && (com.pa.lcrdemo.RegisterConnectionHelper.isDiagnosticEnCours()
                                        || MultiRegisterApiFacadeImpl.isConnectAutoEnCours())) {
                                    com.pa.lcr.lcp.DeliveryController dcAtt = rsm.findLiveControllerByNodeAndSerial(fNode, fSerialId);
                                    if (dcAtt != null && dcAtt.getState() == com.pa.lcr.lcp.DeliveryState.CONNECTED
                                        && !com.pa.lcrdemo.RegisterConnectionHelper.isDiagnosticEnCours()) break;
                                    try { Thread.sleep(300); } catch (Exception ignored) {}
                                }
                                com.pa.lcr.lcp.DeliveryController dcApres = rsm.findLiveControllerByNodeAndSerial(fNode, fSerialId);
                                if (dcApres != null && dcApres.getState() == com.pa.lcr.lcp.DeliveryState.CONNECTED) {
                                    // Le diagnostic ne gère la reprise QUE s'il a réussi pendant l'attente ; s'il a échoué et que le
                                    // registre a été connecté ensuite par autre chose (onglet), c'est ce deep link qui reprend.
                                    if (diagAvant && com.pa.lcrdemo.RegisterConnectionHelper.getDiagnosticSuccesMs() >= debutAttente) {
                                        // Le diagnostic relance lui-même la livraison à son succès (ou décide de ne pas
                                        // la relancer : livraison déjà faite / en cours) — ne pas la lancer en double.
                                        try { com.pa.lcr.lcp.log.LogBus.api(fNode, "[BT-RECHERCHE] registre connecté par le diagnostic — la reprise de la livraison est gérée par le diagnostic"); } catch (Exception ignoredLb) {}
                                        return;
                                    }
                                    String kApres = rsm.findTransportKeyForController(dcApres);
                                    try { com.pa.lcr.lcp.log.LogBus.api(fNode, "[BT-RECHERCHE] registre connecté ailleurs — reprise du deep link"); } catch (Exception ignoredLb) {}
                                    lancerLivraison(kApres != null ? kApres : "", fNode,
                                        fSerialId, woNum, woIdGuid, fProduit, fPresetStr, fBtMac);
                                    return;
                                }
                                // Pas connecté après l'attente : une seule reprise de connect-auto, puis repli direct.
                                com.pa.lcr.lcp.ApiResult raRep = facadeAuto.api_registerConnectAuto(
                                    fSerialId.isEmpty() ? null : fSerialId, fNode, btCibleDL);
                                try { com.pa.lcr.lcp.log.LogBus.api(fNode, "[BT-RECHERCHE] auto-connect (après attente) : code="
                                    + (raRep != null ? raRep.code : "null") + " msg=" + (raRep != null ? raRep.msg : "null")); } catch (Exception ignoredLb) {}
                                if (raRep != null && raRep.code == 1) {
                                    com.pa.lcr.lcp.DeliveryController dcR = (btCleCible != null)
                                        ? rsm.resolveOrCreateForNodeOnTransport(fNode, 255, btCleCible)
                                        : rsm.resolveOrCreateForNode(fNode, 255);
                                    if (dcR != null) {
                                        for (int w = 0; w < 75; w++) {
                                            if (dcR.getState() == com.pa.lcr.lcp.DeliveryState.CONNECTED) break;
                                            try { Thread.sleep(200); } catch (Exception ignored) {}
                                        }
                                        if (dcR.getState() == com.pa.lcr.lcp.DeliveryState.CONNECTED) {
                                            String kR = rsm.findTransportKeyForController(dcR);
                                            lancerLivraison(kR != null ? kR : "", fNode,
                                                fSerialId, woNum, woIdGuid, fProduit, fPresetStr, fBtMac);
                                            return;
                                        }
                                    }
                                }
                            }
                            // Fallback BT explicite
                            android.util.Log.i(TAG, "Auto-connect échoué — connexion BT: " + fBtMac);
                            connectBtByMacAndOpenTab(fBtMac, fNode, serialId, woNum, woIdGuid,
                                fProduit, fPresetStr);
                        } else {
                            android.util.Log.w(TAG, "Registre introuvable — node=" + fNode);

                            // ✅ Rester dans l'APK — pas de finish() pour éviter bounce FSM
                            // Le chauffeur va dans Configure pour connecter le registre
                            final String fWoNumR = woNum;
                            final String fWoIdR  = woIdGuid;
                            final int    fNodeR  = fNode;
                            activity.runOnUiThread(() -> {
                                android.app.AlertDialog.Builder dlg =
                                    new android.app.AlertDialog.Builder(activity);
                                dlg.setTitle("⚠️ Registre non connecté");
                                dlg.setMessage(
                                    "Le registre (node " + fNodeR + " · serial " + fSerialId + ") "
                                    + "n'est pas détecté sur USB-C, Bluetooth, ni réseau TCP (N-Port).\n\n"
                                    + "1. Branchez le câble USB-C du registre\n"
                                    + "   — ou —\n"
                                    + "2. Activez le Bluetooth et connectez le registre\n"
                                    + "   — ou —\n"
                                    + "3. Vérifiez la connexion réseau Wi-Fi vers le N-Port (TCP)\n\n"
                                    + "Ensuite, allez dans l'onglet Configure pour établir\n"
                                    + "la connexion, puis relancez depuis Field Service.");
                                dlg.setPositiveButton("Aller à Configure", (d, w) -> {
                                    activity.showPage(1); // onglet Configure
                                });
                                dlg.setNegativeButton("Annuler", null);
                                dlg.setCancelable(true);
                                dlg.show();
                            });

                            // Logger l'événement
                            logError(fSerialId, woNum, "NO_TRANSPORT",
                                "Registre node=" + fNode + " introuvable sur tous les transports");
                        }
                    }
                } catch (Exception e) {
                    android.util.Log.e(TAG, "Résolution transport ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.Résolution", e); } catch (Exception ignored) {}
                    if (fBtMac != null && !fBtMac.trim().isEmpty()) {
                        connectBtByMacAndOpenTab(fBtMac, fNode, serialId, woNum, woIdGuid,
                            fProduit, fPresetStr);
                    }
                }
            });
        }
    }

    // =========================================================
    // Connexion BT + oneshot/start
    // =========================================================

    // =========================================================
    // Lancer livraison sur transport déjà actif (USB/BT/TCP)
    // =========================================================

    public void lancerLivraison(String transportKey, int node, String serialId,
                                  String woNum, String woIdGuid,
                                  String produit, String presetStr, String mac) {
        lancerLivraison(transportKey, node, serialId, woNum, woIdGuid,
            produit, presetStr, mac, false);
    }

    // ✅ CORRIGÉ (28 août 2026, demande Paul) — skipConnexionCheck ne fait
    // plus rien : la pré-vérification qu'il permettait de sauter
    // (api_registerValidate avant tout armement) a été retirée entièrement
    // — voir commentaire plus bas dans le corps de la méthode. Paramètre
    // conservé pour compatibilité avec tous les appelants existants
    // (RegisterConnectionHelper, MainActivity), sans effet.
    public void lancerLivraison(String transportKey, int node, String serialId,
                                  String woNum, String woIdGuid,
                                  String produit, String presetStr, String mac,
                                  boolean skipConnexionCheck) {
        lancerLivraison(transportKey, node, serialId, woNum, woIdGuid,
            produit, presetStr, mac, skipConnexionCheck, "DEEPLINK");
    }

    // ✅ AJOUTÉ (8 sept 2026, demande Paul — "avertir comment en cours par
    // deeplink, vs new c") — New C (via MainActivity.lancerLivraisonDepuisTab())
    // et le deep link convergent tous deux vers CETTE méthode. sourceOrigine
    // distingue les deux pour le garde-fou "armement déjà en cours"
    // ci-dessous, et pour tout message affiché à l'opérateur.
    public void lancerLivraisonDepuisNewC(String transportKey, int node, String serialId,
                                  String woNum, String woIdGuid,
                                  String produit, String presetStr, String mac) {
        lancerLivraison(transportKey, node, serialId, woNum, woIdGuid,
            produit, presetStr, mac, false, "NEW_C");
    }

    private void lancerLivraison(String transportKey, int node, String serialId,
                                  String woNum, String woIdGuid,
                                  String produit, String presetStr, String mac,
                                  boolean skipConnexionCheck, String sourceOrigine) {
        // ✅ FIX : vérifier AVANT de toucher au tab — l'ancien code rafraîchissait
        // l'UI (upsertRegisterTabFromScan / showPage) même quand un poll était
        // déjà actif, ce qui faisait apparaître le tab en "CONNECTED — prêt"
        // pendant qu'une livraison tournait toujours dessous (désync live/toast).
        if (!activePolls.isEmpty()) {
            android.util.Log.w(TAG, "lancerLivraison: poll déjà actif — ignoré (avant UI)");
            activity.runOnUiThread(() -> activity.toast("↩️ Livraison déjà en cours"));
            return;
        }

        // ❌ RETIRÉ (2 sept 2026, demande Paul — confirmé par log réel
        // nouveau_7.txt) : ce garde-fou causait une boucle infernale
        // (refus -> retournerFieldService() -> finish() -> FieldService
        // renvoie le même deep link -> refus à nouveau), empêchant toute
        // entrée dans l'app. Retiré - la vraie cause du hijacking (Intent
        // jamais consommé) est corrigée séparément dans MainActivity.

        // ✅ CORRIGÉ (28 août 2026, demande Paul — "si je suis dans le tab
        // et que je fais new c il doit directement armer la livraison,
        // juste si je suis en erreur de communication avec le registre
        // qu'il faut partir le diagnostic et continuer le démarrage de
        // livraison") — RETIRÉ : cette pré-vérification (api_registerValidate,
        // une vraie communication LCP) tournait AVANT MÊME de tenter
        // d'armer, à chaque appel — redondante avec le mécanisme qui
        // existe déjà plus bas (errTransport, autour de l'appel réel à
        // api_deliveryOneShotStart) : si l'armement échoue avec une VRAIE
        // erreur de transport, le diagnostic se déclenche déjà, et
        // RegisterConnectionHelper rappelle lancerLivraison() une fois
        // reconnecté. On a déjà un monitoring de connexion constant
        // (tick rapide, keep-alive) — si l'UI affiche connecté, c'est
        // qu'il l'est. Le modèle voulu : armement direct, diagnostic
        // SEULEMENT sur un échec réel constaté à l'armement lui-même —
        // pas une double vérification avant.

        // Ouvrir/activer le tab
        final String fSerialId = serialId != null ? serialId : "";
        final String fWoNum = woNum;
        final String fProduit = produit;
        final String fPresetStr = presetStr;

        // ✅ (4 août 2026, demande Paul : "retarder le deeplink si le tab n'existait
        // pas avant — démarrer la livraison doit être fait après le scan si le tab
        // vient d'être créé") — déterminer AVANT upsertRegisterTabFromScan() si ce
        // tab existe déjà, pour savoir plus bas s'il faut attendre la fin du scan
        // auto produits (RegisterTabFragment.onTabActivated) avant de démarrer.
        boolean tabWasNewBeforeThisCall;
        try {
            String mediaShortCheck = activity.mediaShortFromTransportKey(transportKey);
            String tabKeyCheck = activity.tabKeyOf(mediaShortCheck, node, fSerialId);
            boolean tabExistsInMap = activity.tabExists(tabKeyCheck);
            // ✅ FIX CRITIQUE (12 août 2026, demande Paul — "corrige-moi les 4
            // trous", trou #2 : "tab neuf" apparaissait même sur une 2e
            // livraison) — même cause de fond que resolveIfActiveMatches
            // (MainActivity.java) : tabsByKey est en mémoire seulement, vide
            // après une recréation d'Activity. Avant de conclure "tab neuf",
            // vérifier aussi si une vraie session vivante existe déjà pour ce
            // node+#série dans RegisterSessionManager (singleton applicatif,
            // survit à la recréation) — si oui, ce n'est PAS un tab neuf,
            // même si tabsByKey (cette instance) ne le connaît pas encore.
            boolean sessionSurvivante = false;
            if (!tabExistsInMap && fSerialId != null && !fSerialId.isEmpty()) {
                try {
                    com.pa.lcr.lcp.DeliveryController dcSurv =
                        com.pa.lcr.lcp.RegisterSessionManager.get(activity)
                            .findLiveControllerByNodeAndSerial(node, fSerialId);
                    sessionSurvivante = (dcSurv != null);
                } catch (Exception ignoredSurv) {}
            }
            tabWasNewBeforeThisCall = !tabExistsInMap && !sessionSurvivante;
            android.util.Log.i(TAG, "lancerLivraison: vérif tab existant — transportKey(reçu)=\"" + transportKey
                + "\" mediaShortCheck=\"" + mediaShortCheck + "\" tabKeyCheck=\"" + tabKeyCheck
                + "\" tabExistsInMap=" + tabExistsInMap + " sessionSurvivante=" + sessionSurvivante
                + " tabWasNew=" + tabWasNewBeforeThisCall
                + " tabsByKey.keys=" + activity.debugDumpTabKeys());
        } catch (Exception e) {
            tabWasNewBeforeThisCall = false;
        }
        final boolean fTabWasNew = tabWasNewBeforeThisCall;

        // ✅ AJOUTÉ (8 sept 2026, demande Paul — "il se passe un temps
        // qu'on est incertain si oui ou non on a un deeplink en cours et
        // actif") — trouvé, confirmé par log réel : armementEnCoursParCetteSession
        // n'était posé que juste avant api_deliveryOneShotStart(), bien
        // après la résolution transport/produit/sale_number (plusieurs
        // secondes). New C et le deep link convergent tous deux vers cette
        // méthode (New C via lancerLivraisonDepuisNewC()) mais aucun des
        // deux ne pouvait voir que l'autre était déjà en train de s'armer
        // pendant cette fenêtre — un clic New C suivi ~2s plus tard d'un
        // deep link pour le même WO se sont armés en parallèle, sans se
        // voir, laissant le registre dans un état résiduel non nettoyé.
        // Posé maintenant le plus tôt possible, avec la vraie source — le
        // deuxième arrivant se fait refuser proprement au lieu de foncer
        // en parallèle.
        RegisterTabFragment tabArmEarlyRef = null;
        try {
            String mediaShortEarly = activity.mediaShortFromTransportKey(transportKey);
            String tabKeyEarly = activity.tabKeyOf(mediaShortEarly, node, fSerialId);
            Fragment fEarly = activity.getSupportFragmentManager().findFragmentByTag("regtab_" + tabKeyEarly);
            if (fEarly instanceof RegisterTabFragment) tabArmEarlyRef = (RegisterTabFragment) fEarly;
        } catch (Exception ignoredEarly) {}
        // ✅ AJOUTÉ (23 sept 2026, demande Paul — "le processus est
        // linéaire, pas supposé avoir des processus simultanés") —
        // confirmé par log réel (268→269, apr-5004515→apr-5004512) :
        // le cycle d'initialisation du tab précédent (runInitSequence,
        // les 7 étapes) pouvait encore finir de mettre à jour l'écran
        // pendant qu'un nouvel armement démarrait déjà — activePolls
        // (vérifié plus haut) ne couvre que les vraies livraisons
        // actives, jamais ce cycle d'init lui-même. Contrairement au
        // garde armementEnCoursParCetteSession juste en dessous
        // (refus propre), celui-ci ATTEND plutôt que de refuser —
        // demande explicite de Paul : "on indique veuillez patienter...
        // ensuite on passe la demande", pas un rejet. La vérification
        // PENDING/RUNNING_FLOWING (une vraie livraison active) est déjà
        // faite plus haut (activePolls, ligne ~701) — ce garde-ci ne
        // concerne jamais une vraie livraison, seulement le ménage
        // interne du tab.
        if (tabArmEarlyRef != null && tabArmEarlyRef.initSequenceRunning.get()) {
            android.util.Log.i(TAG, "lancerLivraison: cycle d'initialisation du tab encore en cours — attente avant de procéder");
            com.pa.lcr.lcp.log.LogBus.api(node, "[ARMEMENT] cycle d'initialisation du tab précédent encore en cours — attente");
            activity.runOnUiThread(() -> activity.toast("⏳ Veuillez patienter — un processus est en cours de finalisation"));
            for (int attenteInit = 0; attenteInit < 30 && tabArmEarlyRef.initSequenceRunning.get(); attenteInit++) {
                try { Thread.sleep(300); } catch (Exception ignoredAttenteInit) {}
            }
            if (tabArmEarlyRef.initSequenceRunning.get()) {
                com.pa.lcr.lcp.log.LogBus.api(node, "[ARMEMENT] cycle d'initialisation toujours en cours après 9s — on procède quand même");
            } else {
                com.pa.lcr.lcp.log.LogBus.api(node, "[ARMEMENT] cycle d'initialisation terminé — la demande procède");
            }
        }
        if (tabArmEarlyRef != null) {
            if (tabArmEarlyRef.armementEnCoursParCetteSession) {
                String sourceEnCours = tabArmEarlyRef.armementEnCoursSource != null
                    ? tabArmEarlyRef.armementEnCoursSource : "une autre livraison";
                String sourceAffichee = "DEEPLINK".equals(sourceEnCours) ? "deep link" : "New C";
                android.util.Log.w(TAG, "lancerLivraison: REFUS — armement déjà en cours (" + sourceAffichee + ")");
                com.pa.lcr.lcp.log.LogBus.api(node, "[ARMEMENT] refusé (" + sourceOrigine + ") — déjà en cours par " + sourceAffichee);
                activity.runOnUiThread(() -> activity.toast("⏳ Armement déjà en cours (" + sourceAffichee + ") — patiente"));
                if ("DEEPLINK".equals(sourceOrigine)) {
                    retournerFieldService(woNum, woIdGuid, "erreur_armement_en_cours",
                        buildErrorJson("ARMEMENT_EN_COURS", "Un armement est déjà en cours (" + sourceAffichee + ")"));
                }
                return;
            }
            tabArmEarlyRef.armementEnCoursParCetteSession = true;
            tabArmEarlyRef.armementEnCoursSource = sourceOrigine;
            final RegisterTabFragment tabArmEarlyRefFinal = tabArmEarlyRef;
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                tabArmEarlyRefFinal.armementEnCoursParCetteSession = false;
                tabArmEarlyRefFinal.armementEnCoursSource = null;
            }, 30000);
        }

        activity.runOnUiThread(() -> {
            try {
                if (!transportKey.isEmpty()) {
                    activity.onConfigureMediaActivated(transportKey, "DEEPLINK");
                    // ✅ Détection isLc3 centralisée — un seul mécanisme partagé
                    // (voir MainActivity.resolveIsLc3), plus de logique dupliquée ici.
                    // ✅ CORRIGÉ (27 août 2026, demande Paul — "on devrait déjà
                    // tout avoir avant d'armer la livraison... rien d'autre
                    // ne devrait s'exécuter") — trouvé, confirmé avec
                    // certitude par log réel : focus=true forcé ICI,
                    // inconditionnellement, redéclenchait TOUJOURS
                    // showRegisterFragmentByKey() → onTabActivated() →
                    // runInitSequence() AU COMPLET, même quand on clique NEW
                    // depuis un tab DÉJÀ actif — relançant REGISTRE/PRODUIT/
                    // PRESET/LIVE/RETOUR_WO pile au moment où la livraison
                    // s'arme. fTabWasNew (déjà calculé juste au-dessus)
                    // distingue exactement ce cas : ne force la réactivation
                    // complète QUE si le tab vient vraiment d'être créé,
                    // jamais s'il existait déjà.
                    activity.upsertRegisterTabFromScan(transportKey, node, 255, fSerialId, fTabWasNew,
                            activity.resolveIsLc3(transportKey, node));

                    // ✅ Retry prefill — le tab peut prendre du temps à être créé après auto-connect
                    Runnable prefill = new Runnable() {
                        int attempts = 0;
                        @Override public void run() {
                            try {
                                String mediaShort = activity.mediaShortFromTransportKey(transportKey);
                                String tabKey = activity.tabKeyOf(mediaShort, node, fSerialId);
                                Fragment f = activity.getSupportFragmentManager()
                                    .findFragmentByTag("regtab_" + tabKey);
                                if (f instanceof RegisterTabFragment) {
                                    // ✅ CORRIGÉ (28 août 2026, demande Paul —
                                    // "si on arrive du deeplink, on doit
                                    // valider le produit sur le scan produit
                                    // du registre... si je reviens suite à un
                                    // crash [...] ce qui nécessite le scan
                                    // produit et sa validation") — trouvé :
                                    // ce point d'appel (tab pas encore créé,
                                    // typique d'un deep link arrivant sur un
                                    // tab neuf OU en reprise après crash)
                                    // utilisait la version 3-arg, sans
                                    // woIdGuid — la revalidation forcée du
                                    // produit (ajoutée plus tôt aujourd'hui
                                    // dans prefillFromDeepLink 4-arg) ne se
                                    // déclenchait donc JAMAIS pour ce chemin
                                    // précis. woIdGuid est déjà disponible
                                    // ici (ligne ~112), jamais réassigné.
                                    ((RegisterTabFragment) f).prefillFromDeepLink(
                                        fWoNum, woIdGuid, fProduit, fPresetStr);
                                } else if (attempts++ < 5) {
                                    // Tab pas encore créé — réessayer
                                    activity.getUiHandler().postDelayed(this, 800);
                                }
                            } catch (Exception ignored) {}
                        }
                    };
                    // ✅ CORRIGÉ (8 sept 2026, demande Paul — "un nouveau wo
                    // ne devrait pas avoir de dispute entre lui et l'autre,
                    // le nouveau doit réinitialiser avec sa livraison") —
                    // trouvé : ce délai de 1200ms n'a de raison d'être que
                    // si le tab vient d'être créé (fTabWasNew) — le temps
                    // qu'il existe vraiment dans le FragmentManager. Sur un
                    // tab DÉJÀ actif (2e+ deep link, même tab), le fragment
                    // est trouvable immédiatement — attendre quand même
                    // ouvrait une vraie fenêtre de course : le thread
                    // d'armement (isPeutDemarrerLivraison(), sondé dès
                    // maintenant à 100ms) lisait un état laissé par le WO
                    // PRÉCÉDENT avant que ce Runnable n'ait la chance de le
                    // réinitialiser. Appel synchrone immédiat dans ce cas —
                    // aucun risque d'échec puisque le fragment existe déjà.
                    if (fTabWasNew) {
                        activity.getUiHandler().postDelayed(prefill, 1200);
                    } else {
                        prefill.run();
                    }
                    activity.refreshAllTabsMediaStatus();
                    activity.showPage(0);
                }
            } catch (Exception ignored) {}
        });

        // ✅ Attendre que le média soit READY (max 10s) avant oneshot/start
        boolean ready = false;
        for (int i = 0; i < 20; i++) {
            try { Thread.sleep(500); } catch (Exception ignored) {}
            try {
                java.util.List<com.pa.lcr.lcp.transport.TransportSnapshot> snaps =
                    activity.getMediaTransportManager().listSnapshots();
                if (snaps != null) {
                    for (com.pa.lcr.lcp.transport.TransportSnapshot s : snaps) {
                        if (s != null && transportKey.equals(s.key)
                                && s.status == com.pa.lcr.lcp.transport.TransportStatus.READY) {
                            ready = true;
                            break;
                        }
                    }
                }
                if (ready) break;
            } catch (Exception ignored) {}
        }

        if (!ready) {
            android.util.Log.w(TAG, "lancerLivraison: média non prêt après 10s");
            activity.runOnUiThread(() -> activity.toast("Média non prêt — réessayez"));
            logError(fSerialId, woNum, "MEDIA_NOT_READY", "Média non prêt après 10s");
            retournerFieldService(woNum, woIdGuid, "erreur_media",
                buildErrorJson("MEDIA_NOT_READY", "Média non prêt après 10s"));
            return;
        }

        // ✅ FIX (4 août 2026, demande Paul : "j'arrive de deeplink, je vois le
        // tab usb devenir (off)") — refreshAllTabsMediaStatus() était appelé
        // une seule fois, juste après upsertRegisterTabFromScan() (ligne ~536),
        // AVANT cette boucle d'attente — donc quasi toujours avant que le port
        // USB soit réellement ouvert (énumération/permission USB plus lente que
        // BT). Le tab affichait "(OFF)" à ce moment-là et rien ne le
        // rafraîchissait ensuite, même une fois le média confirmé READY juste
        // au-dessus. On rafraîchit maintenant l'affichage pour refléter l'état
        // réel une fois qu'on SAIT que le média est prêt.
        activity.runOnUiThread(activity::refreshAllTabsMediaStatus);

        // ✅ (4 août 2026, demande Paul) — si ce tab vient d'être créé par cet
        // appel (n'existait pas avant), attendre que le scan auto produits
        // (RegisterTabFragment.onTabActivated → autoScanProduitsSiNecessaire)
        // soit terminé AVANT de démarrer la livraison. Un tab déjà existant
        // (donc déjà scanné lors d'une activation précédente) ne subit AUCUN
        // délai supplémentaire. Max 10s d'attente — best-effort, ne bloque
        // jamais indéfiniment si le fragment n'est pas trouvé ou ne répond pas.
        if (fTabWasNew) {
            boolean scanTermine = false;
            for (int i = 0; i < 20; i++) {
                try {
                    String mediaShort = activity.mediaShortFromTransportKey(transportKey);
                    String tabKey = activity.tabKeyOf(mediaShort, node, fSerialId);
                    Fragment f = activity.getSupportFragmentManager()
                        .findFragmentByTag("regtab_" + tabKey);
                    if (!(f instanceof RegisterTabFragment)
                            || !((RegisterTabFragment) f).isAutoProductScanBusy()) {
                        scanTermine = true;
                        break;
                    }
                } catch (Exception ignored) {
                    scanTermine = true; // best-effort — ne jamais bloquer sur une erreur ici
                    break;
                }
                try { Thread.sleep(500); } catch (Exception ignored) {}
            }
            android.util.Log.i(TAG, "lancerLivraison: attente scan auto produits (tab neuf) — "
                + (scanTermine ? "terminé" : "timeout 10s, poursuite quand même"));
        }

        // Démarrer oneshot/start
        // ✅ CORRIGÉ (2 sept 2026, demande Paul — "on veut savoir si c'est
        // du propane, du gaz, du diesel... actuellement on envoie propane
        // en minuscule alors c'est facile à trouver") — trouvé : ce code
        // faisait TOUJOURS Integer.parseInt(produit) — si FieldService
        // envoie un texte ("propane"), le parsing échouait
        // SILENCIEUSEMENT (catch ignoré), retombant TOUJOURS sur le
        // défaut codé en dur (produit=1), peu importe le vrai produit
        // demandé. resolveProduct()/findByName() (RegisterProductStore)
        // gèrent déjà ce cas correctement (insensible à la casse) —
        // jamais utilisés ici, seulement pour la validation ailleurs.
        int product = 1;
        double preset = 0.0;
        boolean produitEstNumerique = false;
        try { product = Integer.parseInt(produit); produitEstNumerique = true; } catch (Exception ignored) {}
        if (!produitEstNumerique && produit != null && !produit.trim().isEmpty()) {
            try {
                com.pa.lcr.lcp.storage.RegisterProductStore prodStoreArm2 =
                    new com.pa.lcr.lcp.storage.RegisterProductStore(activity);
                com.pa.lcr.lcp.storage.RegisterProductStore.Row rowParNom =
                    prodStoreArm2.findByName(serialId, produit.trim());
                if (rowParNom != null) {
                    product = rowParNom.noteIdx;
                    android.util.Log.i(TAG, "lancerLivraison: produit texte \"" + produit
                        + "\" résolu vers noteIdx=" + product + " (\"" + rowParNom.description + "\")");
                } else {
                    android.util.Log.w(TAG, "lancerLivraison: produit texte \"" + produit
                        + "\" introuvable parmi les produits scannés — défaut=1 utilisé");
                }
            } catch (Exception e) {
                android.util.Log.w(TAG, "lancerLivraison: résolution produit par nom ERR (non-bloquant): " + e.getMessage());
            }
        }
        try { preset  = Double.parseDouble(presetStr); } catch (Exception ignored) {}

        // ✅ AJOUTÉ (25 sept 2026, demande Paul — "utilise le produit
        // réellement résolu par l'app (celui de COMPARAISON_TICKET) car
        // si le produit n'est pas présent dans le registre on rejette
        // la livraison" — confirmé par log réel : deep link de
        // continuation sans produit/preset, fProduct/fPresetD restaient
        // à 0 même si l'app avait déjà correctement résolu produit=1/
        // preset=20.0L via COMPARAISON_TICKET) — si le deep link n'a
        // pas fourni de produit valide, retombe sur la valeur déjà
        // validée par l'app elle-même (initValidatedProductIdx/
        // initValidatedPresetL) plutôt que de rester à 0/vide. Si ces
        // deux-là sont aussi absentes, l'armement échouera de toute
        // façon plus loin (le registre rejette un produit invalide) —
        // ce repli n'invente rien, il réutilise une résolution déjà
        // faite et déjà validée contre le registre.
        // ✅ CORRIGÉ (25 sept 2026, demande Paul — "normalement
        // FieldService envoie toujours le produit, même WO ou un
        // nouveau") — ce repli n'est PAS un cas normal de continuation,
        // c'est une vraie anomalie chaque fois qu'il se déclenche.
        // Trace visible (Support + tab), pas silencieuse, pour qu'on la
        // voie et qu'on trouve la vraie cause plutôt que de la masquer.
        if (product <= 0 && tabArmEarlyRef != null) {
            try { com.pa.lcr.lcp.log.LogBus.api(node, "[PRODUIT-ANOMALIE] deep link reçu SANS produit (attendu: FieldService l'envoie toujours) — wo="
                + woNum + " — repli sur la dernière résolution validée par l'app"); } catch (Exception ignoredAnomalie) {}
            if (tabArmEarlyRef.initValidatedProductIdx != null) {
                product = tabArmEarlyRef.initValidatedProductIdx + 1; // 0-based → 1-based
                android.util.Log.i(TAG, "lancerLivraison: produit absent du deep link — repli sur initValidatedProductIdx="
                    + product);
            }
            if (preset <= 0 && tabArmEarlyRef.initValidatedPresetL != null) {
                preset = tabArmEarlyRef.initValidatedPresetL;
                android.util.Log.i(TAG, "lancerLivraison: preset absent du deep link — repli sur initValidatedPresetL="
                    + preset);
            }
        }

        final int fProduct = product;
        final double fPresetD = preset;
        final String fMac = mac != null ? mac : "";

        // ✅ AJOUTÉ (23 sept 2026, demande Paul) — si "Bon déjà complété"
        // est confirmé par le chauffeur, "Preset déjà atteint" (plus bas,
        // vérification distincte sur le registre) ne doit pas redemander
        // la même chose une deuxième fois pour le même fait.
        boolean bonDejaCompleteConfirme = false;
        // ✅ Même vérification que le bouton C dans RegisterTabFragment (onClick btnC) :
        // comparer au DERNIER enregistrement du WO (getLatestForWo), pas une somme —
        // si ce dernier net >= preset (ou preset non fourni), demander confirmation
        // avant de démarrer une nouvelle livraison sur le même bon.
        try {
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb statusDb =
                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(activity);
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow existing;
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.CumulPreset cumulBon = null;
            try {
                existing = statusDb.getLatestForWo(woNum);
                // ✅ CORRIGÉ (21 oct 2026, demande Paul — « le dépassement du preset tient compte que de la
                // livraison précédente… si on a un total net qui dépasse le preset il faut demander si on
                // annule ou on continue ») — comparait seulement le net de la DERNIÈRE livraison au preset
                // (50, puis 17, puis nouvelle de 50 : le premier 50 était ignoré). Compare maintenant la
                // SOMME des litres nets de toutes les livraisons déjà faites sur ce bon (même stop/produit
                // que le deep link quand il les a fournis), sans les annulations ni les lignes en cours.
                String stopCumul = "", prodCumul = "";
                try {
                    com.pa.lcr.lcp.storage.ActiveDeliveryStore.ActiveDelivery adCumul =
                        new com.pa.lcr.lcp.storage.ActiveDeliveryStore(activity).load();
                    if (adCumul != null && woNum != null && woNum.equals(adCumul.woNum)) {
                        if (adCumul.stopid != null) stopCumul = adCumul.stopid;
                        if (adCumul.productid != null) prodCumul = adCumul.productid;
                    }
                } catch (Exception ignoredAdCumul) {}
                cumulBon = statusDb.cumulPourPreset(woNum, stopCumul, prodCumul);
            } finally {
                try { statusDb.close(); } catch (Exception ignored) {}
            }

            if (cumulBon != null && cumulBon.nbLivraisons > 0) {
                boolean livraisonComplete = (fPresetD <= 0 || cumulBon.totalNet >= fPresetD);
                // ✅ AJOUTÉ (21 sept 2026, demande Paul — "si je suis en
                // running_flowing sur la tablette, je ne devrais même pas
                // voir l'avertissement que le bon est déjà complété car
                // je suis en livraison... il devrait directement aller au
                // statut de la livraison") — trouvé : ce dialogue ne
                // comparait QUE la BD locale (dernier net vs preset),
                // jamais l'état réel du registre. Si une livraison est
                // GENUINEMENT en cours (RUNNING_FLOWING/RUNNING_PAUSED)
                // sur ce registre précis, le dialogue n'a aucun sens —
                // le bon n'est pas "déjà complété", il est en train
                // d'être livré. Vérifie l'état réel avant de considérer
                // le dialogue.
                if (livraisonComplete) {
                    try {
                        com.pa.lcr.lcp.DeliveryController dcVerifEnCours =
                            com.pa.lcr.lcp.RegisterSessionManager.get(activity).getController(transportKey, node);
                        if (dcVerifEnCours != null) {
                            com.pa.lcr.lcp.DeliveryState etatVerifEnCours = dcVerifEnCours.getState();
                            if (etatVerifEnCours == com.pa.lcr.lcp.DeliveryState.RUNNING_FLOWING
                                    || etatVerifEnCours == com.pa.lcr.lcp.DeliveryState.RUNNING_PAUSED) {
                                // ✅ Pas juste sauter le dialogue — une
                                // livraison coule VRAIMENT, un nouvel
                                // armement serait en conflit. On ouvre
                                // directement le tab existant (son statut
                                // réel s'affiche déjà) et on s'arrête là —
                                // jamais de nouvel armement par-dessus.
                                android.util.Log.i(TAG, "lancerLivraison: bon " + woNum
                                    + " déjà complété selon la BD, MAIS livraison réellement en cours (état=" + etatVerifEnCours
                                    + ") — ouverture directe du statut, aucun nouvel armement");
                                activity.upsertRegisterTabFromScan(transportKey, node, 255, serialId, true);
                                return;
                            }
                        }
                    } catch (Exception eVerifEnCours) {
                        android.util.Log.w(TAG, "lancerLivraison: vérif état réel avant dialogue ERR (non-bloquant): " + eVerifEnCours.getMessage());
                    }
                }
                if (livraisonComplete) {
                    android.util.Log.w(TAG, "lancerLivraison: bon " + woNum
                        + " déjà complété (cumul " + cumulBon.detail + " = " + cumulBon.totalNet
                        + "L net, preset=" + fPresetD + "L) — confirmation requise");
                    // ✅ AJOUTÉ (23 sept 2026, demande Paul — "est-ce que tu
                    // vois ces demandes dans logtab et support") — trouvé :
                    // ce dialogue n'écrivait que dans logcat, invisible
                    // dans Support/le tab, contrairement à "Preset déjà
                    // atteint" (déjà visible via [PRESET-CHECK]).
                    try { com.pa.lcr.lcp.log.LogBus.api(node, "[BON-COMPLETE] wo=" + woNum
                        + " déjà complété — cumul " + cumulBon.nbLivraisons + " livraison(s) : " + cumulBon.detail
                        + " = " + cumulBon.totalNet + "L net, preset demandé=" + fPresetD
                        + "L (dernier ticket #" + (existing != null ? existing.ticketNo : "?") + ") — confirmation requise"); } catch (Exception ignoredTraceBonComplete) {}

                    final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                    final boolean[] continuer = {false};
                    final com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.CumulPreset fCumul = cumulBon;
                    final double fPresetAff = fPresetD;

                    activity.runOnUiThread(() -> {
                        chauffeurOuvre();
                        new android.app.AlertDialog.Builder(activity)
                            .setTitle("Bon déjà complété")
                            .setMessage("Le bon " + woNum + " a déjà été livré : "
                                + (fCumul.nbLivraisons > 1 ? fCumul.detail + " = " : "")
                                + String.format(java.util.Locale.CANADA_FRENCH, "%.1f", fCumul.totalNet) + " L net"
                                + (fPresetAff > 0
                                    ? " pour un preset de " + String.format(java.util.Locale.CANADA_FRENCH, "%.1f", fPresetAff) + " L"
                                    : "")
                                + ".\n\n"
                                + "Le preset est déjà atteint. Voulez-vous quand même créer une nouvelle livraison sur ce même bon ?")
                            .setPositiveButton("Continuer", (d, w) -> {
                                continuer[0] = true;
                                chauffeurFerme();
                                latch.countDown();
                            })
                            .setNegativeButton("Annuler", (d, w) -> {
                                continuer[0] = false;
                                chauffeurFerme();
                                latch.countDown();
                            })
                            .setCancelable(false)
                            .show();
                    });

                    try { latch.await(); } catch (InterruptedException ignored) {}

                    // ✅ Traçabilité: enregistrer le choix du chauffeur dans la table event,
                    // que ce soit Continuer ou Annuler — action explicite requise (accountability).
                    logEvent(fSerialId, woNum,
                        continuer[0] ? DeliveryLogStore.LEVEL_INFO : DeliveryLogStore.LEVEL_WARN,
                        continuer[0] ? "BON_DEJA_COMPLETE_CONTINUE" : "BON_DEJA_COMPLETE_ANNULE",
                        "cumul=" + fCumul.detail + " = " + fCumul.totalNet
                            + "L net preset=" + fPresetD + "L — chauffeur a choisi "
                            + (continuer[0] ? "CONTINUER" : "ANNULER"),
                        null);

                    if (!continuer[0]) {
                        // ✅ Annuler = retour simple au tab, sans toast ni retour Field Service.
                        // Le chauffeur reste libre d'utiliser le tab (imprimer, custom print,
                        // voir le total, etc.) — s'il relance le bouton C, le même dialogue
                        // reviendra puisque rien n'a changé dans l'historique.
                        android.util.Log.i(TAG, "lancerLivraison: annulé par le chauffeur (bon déjà complété)");
                        activity.runOnUiThread(() -> activity.showPage(0));
                        return;
                    }
                    android.util.Log.i(TAG, "lancerLivraison: chauffeur confirme — nouvelle livraison sur bon déjà complété");
                    bonDejaCompleteConfirme = true;
                }
            }
        } catch (Exception e) {
            android.util.Log.w(TAG, "lancerLivraison: erreur vérif bon complété — " + e.getMessage());
            try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.lancerLivraison.verifBonComplete", e); } catch (Exception ignored) {}
        }

        try {
            // ✅ FIX régression session 9 : réutiliser le DeliveryController déjà résolu
            // (CONNECTED, socket ouvert) au lieu de créer une nouvelle
            // MultiRegisterApiFacadeImpl — celle-ci ouvrait un second accès au transport
            // et entrait en conflit avec le socket déjà détenu, causant le
            // "Timeout waiting LCP response" même si le DC affichait CONNECTED.
            com.pa.lcr.lcp.RegisterSessionManager rsmOneshot =
                com.pa.lcr.lcp.RegisterSessionManager.get(activity);
            com.pa.lcr.lcp.DeliveryController controllerOneshot =
                rsmOneshot.getController(transportKey, node);

            if (controllerOneshot == null) {
                android.util.Log.w(TAG, "oneshot/start: controller introuvable pour transportKey="
                    + transportKey + " node=" + node);
                logError(fSerialId, woNum, "REGISTER_NOT_READY",
                    "Controller introuvable au moment du oneshot/start");
                retournerFieldService(woNum, woIdGuid, "erreur",
                    buildErrorJson("REGISTER_NOT_READY", "Controller introuvable au moment du oneshot/start"));
                return;
            }

            // ❌ RETIRÉ (4 sept 2026, demande Paul — "l'idee est que
            // j'arrive avec un nouveau wo... il ne devrait pas etre la tant
            // que nous n'avons pas passe au travers des 7 inits et avoir
            // demarre une nouvelle livraison") — ce check se declenchait
            // AVANT meme la tentative d'armement (avant activateExclusive)
            // — a ce moment, aucune nouvelle livraison n'existe encore pour
            // ce WO, donc tout bit "preset atteint" lu ici ne peut venir
            // que d'un reste PHYSIQUE du registre appartenant a une AUTRE
            // livraison (le meme registre sert plusieurs WO dans la
            // journee) — pas pertinent pour un armement qui n'a pas encore
            // eu lieu. Retiré de cette position. Si ce genre d'avertissement
            // doit exister, il doit se trouver APRES les 7 inits, une fois
            // qu'une nouvelle livraison est vraiment demarree pour CE WO —
            // pas comme garde-fou pre-armement.

            // ✅ RECONSTRUIT (9 sept 2026, demande Paul — "j'ai un trouble
            // dans la continuité des tests, pendant un running_flowing ou
            // juste après j'ai eu le bouton bleu qui a coupé la livraison")
            // — trouvé, avec certitude, en retraçant plusieurs vraies
            // sessions aujourd'hui : le retrait ci-dessus avait un vrai
            // motif (un bit "preset atteint" pouvait appartenir à un AUTRE
            // WO), mais New C a ce MÊME risque et le résout déjà en
            // filtrant sur getLatestForWo(woNum) — si le résidu appartient
            // vraiment à CE WO (le cas confirmé toute la journée : même
            // WO, tickets séquentiels, résidu jamais nettoyé entre deux),
            // l'avertissement est légitime. Le 4 sept avait aussi retiré
            // ce check spécifiquement du chemin deep link (raison : "vient
            // déjà avec une vraie demande légitime de FieldService") —
            // mais le registre physique, lui, ne sait pas que la demande
            // est légitime, il garde juste son état matériel. Reconstruit
            // ici, même logique exacte que New C, même filtre par woNum.
            // Différence : aucun humain n'est nécessairement devant
            // l'écran à cet instant (armement automatique) — délai
            // d'attente court, puis continue automatiquement si personne
            // ne répond (FieldService a quand même demandé une vraie
            // livraison), mais tracé clairement dans Support dans les
            // deux cas.
            try {
                int dcDeepLink = controllerOneshot.getLastDelCode();
                boolean presetDejaAtteintDeepLink =
                    (dcDeepLink & com.pa.lcr.lcp.LcpLink.DC_NET_PRESET_REACHED) != 0
                    || (dcDeepLink & com.pa.lcr.lcp.LcpLink.DC_GROSS_PRESET_REACHED) != 0;
                // ✅ AJOUTÉ (9 sept 2026, demande Paul — "il faut penser que
                // pour les livraisons il y aura des délais entre eux, ici
                // c'est que je teste à profusion") — trouvé, avec Paul :
                // c'est intermittent, dépendant du temps que le registre
                // prend RÉELLEMENT à finir de se vider après une livraison
                // — surtout visible en tests rapprochés, moins en usage
                // réel avec plus d'espacement naturel entre deux
                // livraisons. Avant de déranger qui que ce soit, réessaie
                // — même patron que partout ailleurs dans ce fichier (3
                // tentatives) — avec une vraie relecture forcée
                // (requestStatus(), pas juste le cache) entre chaque. Le
                // dialogue ne s'affiche que si le résidu est ENCORE là
                // après ces vraies tentatives.
                int tentativesPresetDeepLink = 0;
                while (presetDejaAtteintDeepLink && tentativesPresetDeepLink < 3) {
                    tentativesPresetDeepLink++;
                    com.pa.lcr.lcp.log.LogBus.api(node, "[PRESET-CHECK] deep link — résidu encore présent (delCode=0x"
                        + Integer.toHexString(dcDeepLink) + "), réessai " + tentativesPresetDeepLink + "/3 après vraie relecture");
                    try {
                        controllerOneshot.requestStatus();
                        // ✅ CORRIGÉ (9 sept 2026, demande Paul — "aucun
                        // scan en arrivant de deeplink") — 800ms → 500ms,
                        // moins de temps grugé avant le début de
                        // l'armement, garde les 3 vraies tentatives.
                        Thread.sleep(500);
                    } catch (Exception ignoredRetryPreset) {}
                    dcDeepLink = controllerOneshot.getLastDelCode();
                    presetDejaAtteintDeepLink =
                        (dcDeepLink & com.pa.lcr.lcp.LcpLink.DC_NET_PRESET_REACHED) != 0
                        || (dcDeepLink & com.pa.lcr.lcp.LcpLink.DC_GROSS_PRESET_REACHED) != 0;
                }
                if (!presetDejaAtteintDeepLink && tentativesPresetDeepLink > 0) {
                    com.pa.lcr.lcp.log.LogBus.api(node, "[PRESET-CHECK] deep link — résidu disparu tout seul après "
                        + tentativesPresetDeepLink + " réessai(s), armement continue sans dialogue");
                }
                // ✅ AJOUTÉ (23 sept 2026, demande Paul) — si "Bon déjà
                // complété" vient déjà d'être confirmé par le chauffeur
                // pour ce même wo, ne pas redemander la même chose via
                // "Preset déjà atteint" — même fait, deux sources.
                if (presetDejaAtteintDeepLink && bonDejaCompleteConfirme) {
                    com.pa.lcr.lcp.log.LogBus.api(node, "[PRESET-CHECK] deep link — sauté, déjà confirmé via Bon déjà complété — wo=" + woNum);
                } else if (presetDejaAtteintDeepLink) {
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb statusDbDeepLink =
                        new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(activity);
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow existingDeepLink;
                    try {
                        existingDeepLink = statusDbDeepLink.getLatestForWo(woNum);
                    } finally {
                        try { statusDbDeepLink.close(); } catch (Exception ignored) {}
                    }
                    com.pa.lcr.lcp.log.LogBus.api(node, "[PRESET-CHECK] deep link — wo=" + woNum + " delCode=0x"
                        + Integer.toHexString(dcDeepLink) + " "
                        + (existingDeepLink == null ? "AUCUNE ligne — reste d'un autre wo, non déclenché" : "ligne trouvée ticket=" + existingDeepLink.ticketNo));
                    if (existingDeepLink != null) {
                        final java.util.concurrent.CountDownLatch presetLatch = new java.util.concurrent.CountDownLatch(1);
                        // ✅ CORRIGÉ (9 sept 2026, demande Paul — "pourquoi
                        // que si je n'ai pas encore répondu à la question,
                        // je suis rendu à running_flowing??? la question
                        // devrait être juste avant d'armer... que ça
                        // reste vraiment bloquant tant que quelqu'un n'a
                        // pas répondu") — retiré le délai automatique de
                        // 15s (et son défaut "Continuer" silencieux) —
                        // attend maintenant vraiment une réponse, sans
                        // jamais continuer tout seul.
                        final boolean[] continuerDeepLink = {false};
                        final int dcFinalDeepLink = dcDeepLink;
                        activity.runOnUiThread(() -> {
                            try {
                                chauffeurOuvre();
                                new android.app.AlertDialog.Builder(activity)
                                    .setTitle("Preset déjà atteint")
                                    .setMessage("Le registre indique que le preset est déjà atteint"
                                        + " (reste d'une livraison précédente non effacée).\n\n"
                                        + "Voulez-vous quand même armer une nouvelle livraison ?")
                                    .setPositiveButton("Continuer", (d, w) -> {
                                        continuerDeepLink[0] = true;
                                        chauffeurFerme();
                                        com.pa.lcr.lcp.log.LogBus.api(node, "[PRESET-CHECK] deep link — chauffeur a choisi CONTINUER (delCode=0x"
                                            + Integer.toHexString(dcFinalDeepLink) + ")");
                                        presetLatch.countDown();
                                    })
                                    .setNegativeButton("Annuler", (d, w) -> {
                                        continuerDeepLink[0] = false;
                                        chauffeurFerme();
                                        com.pa.lcr.lcp.log.LogBus.api(node, "[PRESET-CHECK] deep link — chauffeur a choisi ANNULER (delCode=0x"
                                            + Integer.toHexString(dcFinalDeepLink) + ")");
                                        presetLatch.countDown();
                                    })
                                    .setCancelable(false)
                                    .show();
                            } catch (Exception eDialogDeepLink) {
                                chauffeurFerme();
                                android.util.Log.w(TAG, "[PRESET-CHECK] deep link — dialogue ERR (non-bloquant): " + eDialogDeepLink.getMessage());
                                presetLatch.countDown();
                            }
                        });
                        presetLatch.await();
                        if (!continuerDeepLink[0]) {
                            // ✅ CORRIGÉ (14 sept 2026, demande Paul — "si le
                            // preset est déjà atteint on fait qu'aviser le
                            // livreur si on veut quand même livrer une
                            // nouvelle livraison") — même règle que
                            // PRODUIT_MISMATCH/PRESET_MISMATCH établie plus
                            // tôt ce soir : on avise, on ne renvoie plus à
                            // FieldService. "Annuler" abandonne juste CET
                            // essai d'armement — le chauffeur reste dans le
                            // tab, libre de relancer lui-même (New C ou
                            // bouton vert) une fois le résidu vraiment
                            // nettoyé sur le registre.
                            logError(fSerialId, woNum, "PRESET_DEJA_ATTEINT", "Chauffeur a annulé (delCode=0x" + Integer.toHexString(dcFinalDeepLink) + ")");
                            // ✅ CORRIGÉ (14 sept 2026, demande Paul — bug
                            // trouvé via diff complet, confirmé par un
                            // vrai enregistrement Dataverse qui marchait à
                            // 14:18 et plus après) — trouvé, avec preuve
                            // dans le code : retournerFieldService() était
                            // le SEUL endroit qui nettoie le verrou
                            // ActiveDeliveryStore (PENDING, posé dès la
                            // réception du deep link, ligne ~213). En le
                            // retirant d'ici sans le remplacer, ce verrou
                            // ne se nettoyait plus JAMAIS après un
                            // "Annuler" — bloquant tout deep link suivant,
                            // même pour un WO complètement différent
                            // (garde-fou de handleDeepLink(), tout en
                            // haut). Nettoie directement ici, sans
                            // réintroduire retournerFieldService()/finish().
                            try { new ActiveDeliveryStore(activity).clear(); } catch (Exception ignoredClearPreset) {}
                            return;
                        }
                    }
                }
            } catch (Exception ePresetDeepLink) {
                android.util.Log.w(TAG, "[PRESET-CHECK] deep link — vérification ERR (non-bloquant): " + ePresetDeepLink.getMessage());
            }


            // ✅ FIX #2 : activer le transport en exclusivité avant l'oneshot.
            // getState()==CONNECTED n'est qu'un état FSM en cache — sans
            // activateExclusive(), le transport n'est pas garanti armé pour
            // l'écriture, ce qui produisait un échec quasi instantané
            // (~1s, pas un vrai timeout LCP) déguisé en "Timeout waiting LCP response".
            // Même pattern que RegisterTabFragment.lancerDepuisStore().
            //
            // ✅ FIX (4 août 2026, demande Paul : "quand j'arrive de Deeplink,
            // j'ai un trouble avec le transport usb") — activateExclusive()
            // retourne false si le TransportHandle n'est pas encore enregistré
            // (cas fréquent en USB, énumération plus lente qu'en BT — le check
            // "média READY" plus haut peut réussir avant que le handle exclusif
            // soit prêt). Avant ce fix, un retour false OU une exception étaient
            // tous les deux avalés silencieusement, et le code continuait quand
            // même vers api_deliveryOneShotStart() — garanti d'échouer
            // immédiatement via GuardedTransportIo.requireActive(), déguisé en
            // "orchestration error" sans aucun indice sur la vraie cause.
            // Maintenant : jusqu'à 3 tentatives (150ms d'écart, l'énumération USB
            // peut prendre un instant), loggé si ça échoue quand même, mais on
            // continue toujours vers l'oneshot ensuite (best-effort, comme avant)
            // — seule la visibilité change.
            boolean exclusiveOk = false;
            // ✅ FIX (4 août 2026, demande Paul : "on ne doit jamais oublier
            // l'arrivée du deeplink peu importe le transport trouvé") — avant
            // de voler l'exclusivité ici, vérifier qu'aucune livraison n'est
            // active sur un AUTRE registre déjà en cours ailleurs (même garde
            // que MainActivity.ensureActiveTransport, exposée publiquement
            // via isTransportSwitchSafe() pour que ce chemin direct ne puisse
            // plus le contourner).
            if (!activity.isTransportSwitchSafe(transportKey, "DEEPLINK_ONESHOT")) {
                android.util.Log.w(TAG, "oneshot/start: activateExclusive() BLOQUÉ — livraison active "
                    + "sur un autre registre, transportKey=" + transportKey + " n'est pas le même registre");
                logError(fSerialId, woNum, "TRANSPORT_SWITCH_BLOCKED",
                    "Livraison active sur un autre registre — bascule de transport refusée");
                retournerFieldService(woNum, woIdGuid, "erreur",
                    buildErrorJson("TRANSPORT_SWITCH_BLOCKED",
                        "Une livraison est déjà en cours sur un autre registre"));
                return;
            }
            for (int i = 0; i < 3 && !exclusiveOk; i++) {
                try {
                    exclusiveOk = activity.getMediaTransportManager()
                        .activateExclusive(transportKey, "DEEPLINK_ONESHOT");
                } catch (Exception e) {
                    com.pa.lcr.lcp.log.LogBus.err(node,
                        "DeepLinkHandler.activateExclusive[DEEPLINK_ONESHOT] tentative " + (i + 1), e);
                }
                if (!exclusiveOk) { try { Thread.sleep(150); } catch (Exception ignored) {} }
            }
            if (!exclusiveOk) {
                android.util.Log.w(TAG, "oneshot/start: activateExclusive() a échoué après 3 tentatives"
                    + " pour transportKey=" + transportKey + " — l'oneshot va probablement échouer"
                    + " (transport pas encore armé)");
            }

            // ✅ FIX CRITIQUE (12 août 2026, demande Paul — "corrige-moi les 4
            // trous", trou #3 : registre occupé (rc=0x26 en boucle) au moment
            // d'ARMED, confirmé PAS causé par le registre lui-même — ton propre
            // script isolé reste rapide sur le même matériel) — trouvé : des
            // activités de fond (scan produits, WO-DETECT, CUMUL-WO) ont déjà pu
            // mettre des commandes dans la file du registre juste AVANT ce point
            // — le registre les traite encore quand ARMED arrive une fraction de
            // seconde plus tard. Les gardes d'état existantes (PRESTART/
            // RUNNING_FLOWING) ne couvrent pas cette fenêtre puisqu'on n'est PAS
            // encore en PRESTART à ce moment précis — c'est une question de
            // séquencement, pas d'état. Corrigé : attente courte et bornée (max
            // 2s) si un scan produits est en vol (scanInProgress, ajouté plus tôt
            // aujourd'hui) — laisse sa file se vider avant d'ajouter le vrai
            // démarrage par-dessus, au lieu de les faire compétitionner.
            for (int waitScan = 0; waitScan < 20; waitScan++) {
                if (!controllerOneshot.scanInProgress) break;
                try { Thread.sleep(100); } catch (Exception ignored) {}
            }

            // ✅ AJOUTÉ (28 août 2026, demande Paul — "pas encore réglé le
            // ✅ CORRIGÉ (28 août 2026, demande Paul — "qu'est-ce qui
            // arrive si on pousse le mauvais produit genre du gaz dans du
            // diesel... c'est nous qui armons la livraison, repousse tant
            // que nous n'avons pas validé le produit") — trouvé : mon
            // correctif précédent attendait jusqu'à 3s PUIS ARMAIT QUAND
            // MÊME si la validation n'avait pas conclu — un vrai risque
            // de sécurité (mauvais produit livré), pas juste un
            // désagrément esthétique comme les autres "DÉGRADÉ après 3
            // tentatives" ailleurs dans l'init. Ici : REFUS complet de
            // l'armement si la validation n'a pas conclu après une
            // attente raisonnable (10s, le temps normal d'un vrai scan
            // matériel) — jamais de contournement silencieux. Retourne
            // vers FieldService avec une erreur claire, même patron déjà
            // établi pour les autres échecs génuinement bloquants
            // (POLL_TIMEOUT).
            boolean produitValideAvantArmement = false;
            RegisterTabFragment tabArmRef = null;
            try {
                String mediaShortArm = activity.mediaShortFromTransportKey(transportKey);
                String tabKeyArm = activity.tabKeyOf(mediaShortArm, node, serialId);
                Fragment fArm = activity.getSupportFragmentManager().findFragmentByTag("regtab_" + tabKeyArm);
                if (fArm instanceof RegisterTabFragment) {
                    tabArmRef = (RegisterTabFragment) fArm;
                    // ✅ CORRIGÉ (17 sept 2026, demande Paul — "explique
                    // moi : en reconnexion à froid") — confirmé par log
                    // réel (nouveau_7.txt) : recréation d'Activity entre
                    // deux livraisons (Android tue MainActivity en
                    // arrière-plan, RegisterSessionManager/le socket BT
                    // survit mais tabsByKey repart vide) force une vraie
                    // renégociation matérielle (REGISTRE ~3.8s, PRODUIT
                    // ~5.8s dans le cas mesuré) — ~11s au total, au-delà
                    // des 10s d'origine. Le plafond n'est PAS une attente
                    // fixe (la boucle sort dès isPeutDemarrerLivraison()
                    // vraie, comme avant — le cas chaud normal reste
                    // aussi rapide qu'avant), seulement le MAXIMUM avant
                    // refus a été élargi (100 → 200 itérations de 100ms)
                    // pour couvrir ce cas de reconnexion à froid légitime,
                    // sans affaiblir le refus lui-même contre un registre
                    // réellement en panne.
                    produitValideAvantArmement = attendreInitApprouvee(tabArmRef);
                }
            } catch (Exception ignored) {}

            // ✅ AJOUTÉ (20 oct 2026, demande Paul — BT désappairé alors que l'app croit le BT bon) :
            // log du 20 oct 22:12Z — socket mort (Broken pipe) → contrôleur arrêté → INIT 1/7 REGISTRE
            // ÉCHEC → l'écran de diagnostic "Réessayer" supprime l'onglet → ici l'onglet est introuvable
            // → refus immédiat (erreur_init_non_approuvee), sans jamais tenter la MAC du deep link. La 2e
            // tentative, passée par la connexion BT directe sur cette MAC, a réussi. Avant de refuser :
            // UNE tentative de connexion directe par MAC (même chemin que le repli "Auto-connect échoué"),
            // seulement si l'onglet est introuvable ou si son étape REGISTRE a échoué (pas pour un autre
            // motif de refus), et au plus une fois par bon (woNum + woIdGuid) sur 2 minutes.
            if (!produitValideAvantArmement && mac != null && !mac.trim().isEmpty()
                    && (tabArmRef == null || tabArmRef.isRegistreInitEchec())
                    && reconnexionDirecteAutorisee(woNum, woIdGuid)) {
                com.pa.lcr.lcp.log.LogBus.api(node, "[ARMEMENT] " + (tabArmRef == null ? "onglet introuvable" : "étape REGISTRE en échec")
                    + " — reconnexion directe BT " + mac.trim() + " avant de refuser (wo=" + woNum + ")");
                // ✅ AJOUTÉ (20 oct 2026, demande Paul — "la partie diagnostique a demandé le pin") : log du
                // 20 oct 23:18Z — registre désappairé, ce chemin (reconnexion directe) n'appelait pas
                // l'appairage automatique (aucune ligne [APPAIRAGE], ~9,5 s d'attente 23:18:05 → 23:18:15) :
                // le système a donc demandé le PIN à l'utilisateur. Même appairage automatique (PIN 0000)
                // que le chemin principal du deep link ; sans effet si la MAC est déjà appairée.
                try {
                    BtAutoPairing.Resultat rPairRetry = BtAutoPairing.assurerAppairage(
                        activity, mac.trim(), node,
                        () -> activity.runOnUiThread(() -> activity.toast("🔗 Appairage du registre...")));
                    if (!rPairRetry.ok) {
                        logError(serialId, woNum, "BT_PAIRING", rPairRetry.raison);
                    }
                } catch (Exception ePairRetry) {
                    try { com.pa.lcr.lcp.log.LogBus.err(node, "DeepLinkHandler.appairageReconnexion", ePairRetry); }
                    catch (Exception ignoredPairRetry) {}
                }
                connectBtByMacAndOpenTab(mac.trim(), node, serialId, woNum, woIdGuid, fProduit, fPresetStr);
                return;
            }

            if (!produitValideAvantArmement) {
                android.util.Log.w(TAG, "lancerLivraison: REFUS armement — initialisation (7 étapes) jamais approuvée après 30s");
                logError(serialId, woNum, "INIT_NON_APPROUVEE", "Initialisation jamais complétée avant armement (registre/produit/preset/live/retour_wo) — livraison refusée par sécurité | "
                    + (tabArmRef != null ? tabArmRef.diagnosticPorteArmement() : "[ARMEMENT-PORTE] onglet introuvable"));
                retournerFieldService(woNum, woIdGuid, "erreur_init_non_approuvee",
                    buildErrorJson("INIT_NON_APPROUVEE", "L'initialisation n'a pas pu se compléter avant l'armement — livraison refusée par sécurité. Réessayez, ou vérifiez le registre."));
                return;
            }

            // ✅ AJOUTÉ (28 août 2026, demande Paul — "tu as oublié la
            // règle si c'est pas le bon produit on cancel la livraison
            // defacto") — la validation a CONCLU, mais a-t-elle trouvé le
            // BON produit ? Même règle déjà établie pour le bouton local
            // (startNewDeliveryC()), jamais répliquée ici — annulation
            // franche, pas un défaut silencieux sur un produit différent
            // de celui attendu par FieldService.
            if (produitMismatchBloque(tabArmRef, serialId, woNum)) return;

            // ✅ CORRIGÉ (2 sept 2026, demande Paul — "je dirais même que le
            // running_flowing ne devrait jamais démarrer si j'ai pas le
            // sales_number et mais si j'ai le ticket_number c'est bon") —
            // trouvé (en validant mon propre correctif) : api_readTicketNo23Frais()
            // ne convient PAS ici — elle a déjà un repli horodatage
            // intégré qui masque l'échec au lieu de le révéler. Utilise
            // maintenant api_readSaleNumberRaw() (vraie lecture brute,
            // sans repli), avec acceptation si un ticket_number est déjà
            // connu (cas de reprise), exactement comme demandé.
            try {
                // ✅ AJOUTÉ (2 sept 2026, en élargissant la vérification
                // comme demandé) — trouvé : ce garde-fou n'avait AUCUN
                // retry, contrairement à la validation produit (jusqu'à
                // 10s). Une simple lenteur temporaire de communication LCP
                // (pas un vrai registre réinitialisé) aurait causé un
                // faux refus. 3 tentatives, court délai, avant de refuser.
                String saleRaw = lireSaleNumberAvecAttente(controllerOneshot, node, "lancerLivraison");
                boolean saleOk = saleRaw != null && !saleRaw.trim().isEmpty() && !"0".equals(saleRaw.trim());
                String ticketDejaConnu = (tabArmRef != null) ? tabArmRef.getLastKnownTicketNo() : null;
                boolean ticketOk = ticketDejaConnu != null && !ticketDejaConnu.trim().isEmpty();
                if (!saleOk && !ticketOk) {
                    android.util.Log.w(TAG, "lancerLivraison: REFUS armement — ni sale_number ni ticket_number déjà connu");
                    logError(serialId, woNum, "SALE_NUMBER_INDISPONIBLE",
                        "Ni sale_number lisible ni ticket_number déjà connu avant armement");
                    retournerFieldService(woNum, woIdGuid, "erreur_sale_number_indisponible",
                        buildErrorJson("SALE_NUMBER_INDISPONIBLE",
                            "Impossible de lire sale_number sur le registre et aucun ticket_number déjà connu — armement refusé"));
                    return;
                }
            } catch (Exception ePreArm) {
                android.util.Log.w(TAG, "lancerLivraison: REFUS armement — vérification sale_number ERR: " + ePreArm.getMessage());
                logError(serialId, woNum, "SALE_NUMBER_INDISPONIBLE", "Vérification sale_number ERR: " + ePreArm.getMessage());
                retournerFieldService(woNum, woIdGuid, "erreur_sale_number_indisponible",
                    buildErrorJson("SALE_NUMBER_INDISPONIBLE", "Vérification sale_number/ticket_number a échoué"));
                return;
            }

            // ❌ RETIRÉ (4 sept 2026, demande Paul — "si on fait new C,
            // valider le preset") — ce check ne doit PAS s'appliquer au
            // deep link, seulement à new C (action locale de l'opérateur,
            // sans validation externe préalable) — un deep link vient
            // déjà avec une vraie demande légitime de FieldService. Déplacé
            // dans startNewDeliveryC() (RegisterTabFragment), retiré d'ici.


            // ❌ RETIRÉ (4 sept 2026, demande Paul — "il doit y avoir un
            // thread après l'autre même pas un délai x... Queued timeout"
            // confirmé par log réel) — mon Thread.sleep(100) bloquait
            // btExec, le MÊME thread que celui qui gère la vraie
            // communication protocole avec le registre (envoi/réception
            // des commandes) — causant un vrai timeout côté matériel
            // ("Queued timeout last=0x26") et une fin prématurée de la
            // livraison. Un vrai sleep() bloquant sur un thread partagé
            // avec la communication temps réel n'est jamais la bonne
            // solution — retiré entièrement.

            if (tabArmRef != null) {
                tabArmRef.armementEnCoursParCetteSession = true;
                // ✅ AJOUTÉ (2 sept 2026, en validant mon propre correctif)
                // — filet de sécurité temporel : aucun try/catch n'entoure
                // l'appel d'armement lui-même (juste en dessous) — une
                // vraie exception non prévue laisserait ce drapeau bloqué
                // à true pour toujours, empêchant définitivement l'init de
                // ce tab. Levée automatique après 30s, peu importe ce qui
                // se passe entre-temps — le finally normal (plus loin)
                // lève le drapeau bien avant dans le cas normal, ce filet
                // ne sert que si tout le reste échoue silencieusement.
                final RegisterTabFragment tabArmRefFinal = tabArmRef;
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                    tabArmRefFinal.armementEnCoursParCetteSession = false;
                    tabArmRefFinal.armementEnCoursSource = null;
                }, 30000);
            }
            com.pa.lcr.lcp.ApiResult r = controllerOneshot.api_deliveryOneShotStart(
                woNum, fProduct, fPresetD, null);

            // ✅ FIX #3 : la détection de timeout ne regardait que r.msg, qui vaut
            // toujours "Delivery OneShot: 0 - orchestration error" — le mot
            // "timeout" est dans r.data.detail (JSON imbriqué). Le retry ne se
            // déclenchait donc jamais, avant comme après le fix #1.
            boolean isTimeout = false;
            if (r != null && r.code == 0) {
                if (r.msg != null && r.msg.toLowerCase().contains("timeout")) isTimeout = true;
                if (!isTimeout && r.data != null) {
                    String detail = r.data.optString("detail", "");
                    if (detail.toLowerCase().contains("timeout")) isTimeout = true;
                }
            }

            if (isTimeout) {
                android.util.Log.w(TAG, "oneshot/start: timeout LCP — retry dans 1.5s");
                try { Thread.sleep(1500); } catch (Exception ignored) {}
                r = controllerOneshot.api_deliveryOneShotStart(
                    woNum, fProduct, fPresetD, null);
                android.util.Log.i(TAG, "oneshot/start retry: code=" + r.code + " msg=" + r.msg);
            }

            android.util.Log.i(TAG, "oneshot/start: code=" + r.code + " msg=" + r.msg);

            if (r.code == 1) {
                String jobId = (r.data != null) ? r.data.optString("jobId", null) : null;
                // ✅ AJOUTÉ (22 sept 2026, demande Paul — trace du début
                // à la fin du processus de livraison, visible dans
                // Support ET le tab (LogBus alimente les deux). Purement
                // additif — aucune lecture supplémentaire, aucun
                // changement à la logique de décision existante.
                try { com.pa.lcr.lcp.log.LogBus.api(node, "[LIVRAISON] armement démarré — wo="
                    + woNum + " jobId=" + jobId); } catch (Exception ignoredTraceArm) {}
                logEvent(fSerialId, woNum, DeliveryLogStore.LEVEL_INFO,
                    "ONESHOT_START", "ARMED jobId=" + jobId, null);
                // ✅ (ajouté 3 août 2026, demande Paul : "RUNNING_FLOWING pas supposé
                // ne pas s'afficher") — forcer le rafraîchissement immédiat du tab sur
                // LE MÊME controller qui vient d'armer la livraison, au lieu d'attendre
                // passivement pollJobUntilDone() (qui interroge via une facade séparée
                // et ne pousse jamais à travers le listener UI du tab). Même appel que
                // runStatusBLikeButton() dans RegisterTabFragment pour Status(B).
                try {
                    controllerOneshot.requestStatus();
                    Thread.sleep(200);
                    controllerOneshot.requestLiveSample();
                } catch (Exception ignored) {}
                if (jobId != null && !jobId.isEmpty()) {
                    // ✅ AJOUTÉ (28 août 2026, demande Paul — "on va
                    // ajouter le ticket de livraison en table avec le
                    // statut running_flowing... si jamais on a un crash
                    // une réinstallation on veut être en mesure de la
                    // reprendre") — écriture initiale, dès l'armement
                    // réussi, AVANT même que le flow ne commence. Utilise
                    // upsertByJobId() (pas insertDelivery()) — job_id
                    // sert d'ancre stable, ticket_no n'étant pas encore
                    // connu à ce stade. Même structure JSON que les autres
                    // backups déjà en place (onDeliveryEnded, annulation)
                    // — écrasée par la vraie fin une fois la livraison
                    // terminée (voir jobId réutilisé comme clé de mise à
                    // jour, pas de nouvelle écriture séparée).
                    try {
                        final String fMacPourArm = fMac.isEmpty() ? transportKey : fMac;
                        // ✅ AJOUTÉ (28 août 2026, demande Paul — "tu as
                        // tout pour récupérer sur un crash ou bd
                        // vierge... le sales_number qui s'applique
                        // aussitôt qu'on fait running_flowing") — trouvé :
                        // ticket_no/sale_no restaient vides à l'armement,
                        // alors que sale_number (contrairement au vrai
                        // ticket_number, qui exige une impression) est
                        // lisible presque immédiatement dès que le flow
                        // démarre. Lecture fraîche ici, même fonction
                        // déjà utilisée ailleurs (repli sale_number déjà
                        // intégré dans readTicketNo23() lui-même).
                        // ✅ CORRIGÉ (2 sept 2026, demande Paul — "avant
                        // d'armer une livraison on doit lire le
                        // ticket_number et/ou le sales_number. si
                        // l'impression est obligatoire on attend la fin
                        // de la livraison pour avoir le ticket_number, si
                        // l'impression n'est pas obligatoire tu utilises
                        // comme ticket_number le sales_number") — trouvé
                        // (en corrigeant ma propre erreur) : tester
                        // "ticketArm.isEmpty()" ne fonctionne JAMAIS —
                        // api_readTicketNo23Frais() a son propre repli
                        // horodatage interne, jamais vide. Vraie décision
                        // binaire ici : impression obligatoire → ticketArm
                        // reste tel quel (le vrai ticket viendra à la
                        // fin) ; pas obligatoire → sale_number (déjà lu
                        // et validé par le garde-fou) sert directement de
                        // ticket_number, sans attendre.
                        String ticketArm;
                        boolean impressionObligatoireArm = true;
                        try { impressionObligatoireArm = !controllerOneshot.api_isTicketRequiredNeverPrint(); } catch (Exception ignoredReqArm) {}
                        if (impressionObligatoireArm) {
                            ticketArm = "";
                            android.util.Log.i(TAG, "lancerLivraison: impression obligatoire — ticket_number attendu à la fin de la livraison");
                        } else {
                            String saleFallbackArm = null;
                            try { saleFallbackArm = controllerOneshot.api_readSaleNumberRaw(); } catch (Exception ignoredSaleArm) {}
                            ticketArm = (saleFallbackArm != null && !saleFallbackArm.trim().isEmpty() && !"0".equals(saleFallbackArm.trim()))
                                ? saleFallbackArm.trim() : "";
                            android.util.Log.i(TAG, "lancerLivraison: impression non obligatoire — sale_number utilisé comme ticket_number=" + ticketArm);
                        }
                        // besoin d'attendre une éventuelle récupération
                        // ultérieure pour les capturer. description/code/
                        // type recherchés via RegisterProductStore, même
                        // principe déjà établi dans la fonction de
                        // récupération.
                        String descArm = "";
                        String codeArm = "";
                        int typeArm = -1;
                        // ✅ CORRIGÉ (25 sept 2026, demande Paul — "une
                        // fois le produit validé avec le produit du
                        // registre, c'est cette valeur-là qu'on veut,
                        // celle de la table produit... on reconstruit
                        // toujours la table produit en arrivant sur le
                        // tab, car la description peut changer pendant
                        // la journée... on doit être fidèle à ce que l'on
                        // a dans le registre") — source PRIMAIRE : le Row
                        // COMPLET déjà validé par RegisterTabFragment
                        // (COMPARAISON_TICKET/PRODUIT), au même instant
                        // que initValidatedProductIdx — jamais une
                        // deuxième recherche séparée qui pourrait
                        // diverger de ce qui a vraiment été confirmé
                        // contre le registre. La recherche par
                        // index/nom ci-dessous ne reste qu'un filet de
                        // secours, si cette valeur n'est pas disponible
                        // (ex. armement sans validation deep link
                        // préalable, comme New C).
                        if (tabArmEarlyRef != null && tabArmEarlyRef.initValidatedProductRow != null) {
                            com.pa.lcr.lcp.storage.RegisterProductStore.Row rowValide = tabArmEarlyRef.initValidatedProductRow;
                            descArm = rowValide.description != null ? rowValide.description : "";
                            codeArm = rowValide.productCode != null ? rowValide.productCode : "";
                            typeArm = rowValide.productType;
                            android.util.Log.i(TAG, "Recherche produit (armement) — utilise le Row déjà validé (COMPARAISON_TICKET) — description=\""
                                + descArm + "\"");
                        } else if (tabArmEarlyRef != null && tabArmEarlyRef.initValidatedProductIdx != null) {
                            // ✅ AJOUTÉ (25 sept 2026, demande Paul —
                            // "option 2" confirmée — initValidatedProductIdx
                            // se fixe à HUIT endroits différents dans
                            // RegisterTabFragment, mais initValidatedProductRow
                            // (le Row complet) n'était posé qu'à UN seul —
                            // confirmé par log réel : ce test précis est
                            // passé par un AUTRE de ces huit chemins
                            // (COMPARAISON_TICKET via backup JSON), laissant
                            // initValidatedProductRow à null malgré un idx
                            // valide. Plutôt que de patcher les huit
                            // endroits un par un, un seul point central ici
                            // : si l'index est connu mais pas le Row
                            // complet, une vraie lecture fraîche de la
                            // table produit (reconstruite à chaque arrivée
                            // sur le tab, fidèle au registre maintenant),
                            // peu importe lequel des huit chemins a validé
                            // cet index.
                            try {
                                com.pa.lcr.lcp.storage.RegisterProductStore prodStoreIdxSeul =
                                    new com.pa.lcr.lcp.storage.RegisterProductStore(activity);
                                com.pa.lcr.lcp.storage.RegisterProductStore.Row rowParIdx =
                                    prodStoreIdxSeul.findByNoteIdx(fSerialId, tabArmEarlyRef.initValidatedProductIdx + 1);
                                if (rowParIdx != null) {
                                    descArm = rowParIdx.description != null ? rowParIdx.description : "";
                                    codeArm = rowParIdx.productCode != null ? rowParIdx.productCode : "";
                                    typeArm = rowParIdx.productType;
                                    android.util.Log.i(TAG, "Recherche produit (armement) — Row absent, relecture fraîche par index="
                                        + (tabArmEarlyRef.initValidatedProductIdx + 1) + " → description=\"" + descArm + "\"");
                                }
                            } catch (Exception ignoredProdIdxSeul) {}
                        }
                        try {
                            com.pa.lcr.lcp.storage.RegisterProductStore prodStoreArm =
                                new com.pa.lcr.lcp.storage.RegisterProductStore(activity);
                            java.util.List<com.pa.lcr.lcp.storage.RegisterProductStore.Row> lignesArm =
                                descArm.isEmpty() ? prodStoreArm.getAll(fSerialId, node) : java.util.Collections.emptyList();
                            if (!descArm.isEmpty()) {
                                // déjà résolu via le Row validé ci-dessus — rien de plus à faire ici
                            } else {
                            android.util.Log.i(TAG, "Recherche produit (armement) — serialId=\"" + fSerialId
                                + "\" node=" + node + " → " + lignesArm.size() + " ligne(s) trouvée(s)");
                            // ✅ AJOUTÉ (28 août 2026, demande Paul — "ou est
                            // le code produit, ou est le type de produit...
                            // j'arrive d'un running flowing et j'ai pas ça")
                            // — trouvé (fichier réel : active_product=1
                            // présent, mais description/code/type tous
                            // vides) : getAll(serialId, node) peut revenir
                            // vide si node ne correspond pas exactement à
                            // celui utilisé lors de l'écriture réelle
                            // (store.upsertAll dans api_scanProductNames()).
                            // Repli sur getAll(serialId) SANS node — déjà
                            // prévu dans RegisterProductStore lui-même pour
                            // ce genre de cas.
                            if (lignesArm.isEmpty()) {
                                lignesArm = prodStoreArm.getAll(fSerialId);
                                android.util.Log.i(TAG, "Recherche produit (armement) — repli sans node → "
                                    + lignesArm.size() + " ligne(s) trouvée(s)");
                            }
                            for (com.pa.lcr.lcp.storage.RegisterProductStore.Row ligneArm : lignesArm) {
                                // ✅ CORRIGÉ (2 sept 2026, demande Paul —
                                // "je n'ai pas dans la section init...
                                // comment veux-tu reconstruire la
                                // livraison") — trouvé le VRAI bug :
                                // noteIdx = idx + 1 (1-indexé, voir
                                // LcpLink.java) — cette comparaison
                                // soustrayait 1 à tort ("noteIdx ==
                                // fProduct - 1"), ne trouvant JAMAIS la
                                // bonne ligne, dans TOUS les points
                                // d'écriture d'aujourd'hui (armement, fin
                                // normale, récupération, annulation,
                                // retour WO) — confirmé par les deux
                                // fichiers réels de Paul, description/
                                // code/type vides dans les deux, malgré
                                // le scan ayant réussi.
                                if (ligneArm.noteIdx == fProduct) {
                                    descArm = ligneArm.description;
                                    codeArm = ligneArm.productCode;
                                    typeArm = ligneArm.productType;
                                    break;
                                }
                            }
                            // ✅ AJOUTÉ (25 sept 2026, demande Paul — "il
                            // faut tout de même avoir dans le JSON du
                            // running_flowing produit, code produit, type
                            // produit... si on doit reconstruire le ticket
                            // on doit l'avoir") — filet de sécurité
                            // supplémentaire : si la recherche par index
                            // (fProduct) n'a rien trouvé, réessaie par NOM
                            // — le même texte brut envoyé par le deep
                            // link (ex. "propane"), même comparaison que
                            // RegisterTabFragment.resolveProduct() utilise
                            // déjà avec succès pour la validation. Deux
                            // chances de trouver le produit plutôt qu'une
                            // seule — jamais vide sans avoir vraiment
                            // essayé les deux méthodes.
                            if (descArm.isEmpty() && produit != null && !produit.trim().isEmpty()) {
                                for (com.pa.lcr.lcp.storage.RegisterProductStore.Row ligneArmNom : lignesArm) {
                                    if (ligneArmNom.matchesName(produit)) {
                                        descArm = ligneArmNom.description;
                                        codeArm = ligneArmNom.productCode;
                                        typeArm = ligneArmNom.productType;
                                        android.util.Log.i(TAG, "Recherche produit (armement) — repli par nom réussi pour \""
                                            + produit + "\" → noteIdx=" + ligneArmNom.noteIdx);
                                        break;
                                    }
                                }
                            }
                            } // fin du "else" (descArm.isEmpty()) — filet de secours par index/nom
                        } catch (Exception e) {
                            android.util.Log.w(TAG, "Recherche produit (armement) ERR (non-bloquant): " + e.getMessage());
                        }
                        String[] guidsArm = guidsLivraison(jobId, woNum, tabArmRef);
                        // ✅ AJOUTÉ (19 nov 2026) — calculé UNE fois : la BD ET le fichier JSON de départ portent le même payload
                        // (avant, le JSON de départ n'avait que status/job_id et perdait l'imputabilité du produit forcé).
                        final String payloadArmExtra = buildArmementPayloadExtra(tabArmRef, jobId, fProduct, fPresetD, node, descArm, codeArm, typeArm);
                        android.content.ContentValues cvArm =
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.construireLivraisonComplete(
                                jobId, woNum, woIdGuid, ticketArm, ticketArm,
                                0.0, 0.0, fSerialId, node, fMacPourArm,
                                fProduct, descArm, codeArm, typeArm, fPresetD,
                                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_ORIGINAL,
                                "RUNNING_FLOWING",
                                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING,
                                payloadArmExtra,
                                guidsArm[0], guidsArm[1]);
                        cvArm.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SOURCE, "ARMEMENT");
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbArm =
                            new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(activity);
                        try {
                            dbArm.upsertByJobId(cvArm);
                        } finally {
                            try { dbArm.close(); } catch (Exception ignored) {}
                        }
                        android.util.Log.i(TAG, "Livraison enregistrée dès l'armement — jobId=" + jobId + " wo=" + woNum
                            + " produit=" + fProduct + " preset=" + fPresetD);

                        org.json.JSONObject backupPayloadArm =
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.construireJsonLivraisonComplet(
                                jobId, woNum, woIdGuid, ticketArm, ticketArm,
                                0.0, 0.0, fSerialId, node, fMacPourArm,
                                fProduct, descArm, codeArm, typeArm, fPresetD,
                                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_ORIGINAL,
                                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING,
                                payloadArmExtra,
                                guidsArm[0], guidsArm[1]);
                        com.pa.lcr.lcp.storage.LocalDeliveryBackup.backupDeliveryAsync(
                            activity.getApplicationContext(), woNum, jobId, backupPayloadArm);
                    } catch (Exception e) {
                        android.util.Log.w(TAG, "Enregistrement initial (armement) ERR (non-bloquant): " + e.getMessage());
                    } finally {
                        if (tabArmRef != null) {
                            tabArmRef.armementEnCoursParCetteSession = false;
                            tabArmRef.armementEnCoursSource = null;
                        }
                    }

                    activity.runOnUiThread(() ->
                        activity.toast("📦 Livraison démarrée — " + woNum));
                    pollJobUntilDone(jobId, node, woNum, woIdGuid, fSerialId,
                        fMac.isEmpty() ? transportKey : fMac, true);
                }
            } else {
                if (tabArmRef != null) {
                    tabArmRef.armementEnCoursParCetteSession = false;
                    tabArmRef.armementEnCoursSource = null;
                }
                android.util.Log.w(TAG, "oneshot/start code=0: " + r.msg);
                android.util.Log.w(TAG, "oneshot/start detail: " + (r.data != null ? r.data.toString() : "null"));
                logEvent(fSerialId, woNum, DeliveryLogStore.LEVEL_WARN,
                    "ONESHOT_ERROR", r.msg, r.data != null ? r.data.toString() : null);

                // ✅ Détecter ticket pending — ne pas retourner dans FSM
                // ds=0x0400 = ticketPending sur le registre
                boolean ticketPending = false;
                if (r.data != null) {
                    ticketPending = r.data.optBoolean("ticketPending", false)
                        || r.data.optInt("delStatus", 0) == 0x0400;
                }
                if (r.msg != null && r.msg.toLowerCase().contains("ticket")) {
                    ticketPending = true;
                }

                if (ticketPending) {
                    // Ticket pending — rester dans l'APK, alerter le chauffeur
                    android.util.Log.w(TAG, "oneshot/start: ticket pending — rester dans APK");
                    activity.runOnUiThread(() ->
                        activity.toast("⚠️ Ticket en attente — imprimez le ticket précédent avant de démarrer"));
                    activity.runOnUiThread(() -> activity.showPage(0));
                } else {
                    // Erreur orchestration — rester dans l'APK (pas de finish() pour éviter bounce FSM)
                    android.util.Log.w(TAG, "oneshot/start: orchestration error — rester dans APK");

                    // ✅ AJOUTÉ (14 sept 2026, demande Paul — "je voudrais un
                    // log dans le support et dans fieldservice") — trouvé :
                    // le "Preset mismatch" détecté par
                    // DeliveryController.api_deliveryOneShotStart() (écart
                    // entre le preset demandé et le preset réellement relu
                    // sur le registre après écriture, PRESET_MISMATCH)
                    // avait déjà une trace générique dans Support (le
                    // logEvent("ONESHOT_ERROR", r.msg, ...) juste plus haut,
                    // ligne ~1539, tourne pour TOUT r.code==0, preset
                    // mismatch inclus) — mais AUCUN message à FieldService
                    // (contrairement à PRODUIT_MISMATCH et
                    // INIT_NON_APPROUVEE, qui ont les deux), et un toast
                    // TROMPEUR ("Registre non disponible") au chauffeur au
                    // lieu du vrai problème. Détection dédiée ici (même
                    // texte que le msg source, "Preset mismatch", jamais
                    // traduit ailleurs), avant la logique TRANSPORT — un
                    // mismatch de preset n'est pas une déconnexion, jamais
                    // de relance automatique appropriée pour ce cas.
                    boolean presetMismatch = r.msg != null
                        && r.msg.toLowerCase(java.util.Locale.ROOT).contains("preset mismatch");
                    if (presetMismatch) {
                        String presetRequested = (r.data != null) ? r.data.optString("preset_requested", "") : "";
                        String presetApplied   = (r.data != null) ? r.data.optString("preset_applied", "") : "";
                        String raisonPresetMismatch = "Preset demandé=" + presetRequested
                            + "L, preset réellement appliqué sur le registre=" + presetApplied + "L";
                        android.util.Log.w(TAG, "lancerLivraison: REFUS armement — mismatch preset: " + raisonPresetMismatch);
                        logError(fSerialId, woNum, "PRESET_MISMATCH", raisonPresetMismatch);
                        // ✅ CORRIGÉ (14 sept 2026, demande Paul — bug
                        // trouvé via diff complet, confirmé par un vrai
                        // enregistrement Dataverse qui marchait à 14:18 et
                        // plus après) — retournerFieldService() était le
                        // SEUL endroit qui nettoie le verrou
                        // ActiveDeliveryStore (PENDING). En le retirant
                        // plus bas sans le remplacer, ce verrou ne se
                        // nettoyait plus JAMAIS ici. Nettoyé directement,
                        // sans réintroduire retournerFieldService()/finish().
                        try { new ActiveDeliveryStore(activity).clear(); } catch (Exception ignoredClearPresetMismatch) {}
                        // ✅ CORRIGÉ (14 sept 2026, demande Paul — "on veut
                        // laisser le livreur faire le changement dans
                        // produit ou preset pour ensuite lancer la
                        // livraison bouton vert avec les changements") —
                        // même correctif que PRODUIT_MISMATCH juste
                        // au-dessus : ne renvoie plus à FieldService.
                        // Affiche le dialogue, puis RESTE dans le tab —
                        // edtPreset reste éditable, btnC reste disponible
                        // pour que le chauffeur corrige et relance
                        // lui-même via startNewDeliveryC().
                        final java.util.concurrent.CountDownLatch presetMismatchLatch =
                            new java.util.concurrent.CountDownLatch(1);
                        final String fRaisonPresetMismatch = raisonPresetMismatch;
                        activity.runOnUiThread(() -> {
                            try {
                                new android.app.AlertDialog.Builder(activity)
                                    .setTitle("Preset non appliqué sur le registre")
                                    .setMessage(fRaisonPresetMismatch + "\n\nCorrigez le preset à l'écran, puis appuyez sur \"Lancer la livraison\".")
                                    .setPositiveButton("OK", (d, w) -> presetMismatchLatch.countDown())
                                    .setCancelable(false)
                                    .show();
                            } catch (Exception eDialogPreset) {
                                android.util.Log.w(TAG, "[PRESET-MISMATCH] dialogue ERR (non-bloquant): " + eDialogPreset.getMessage());
                                presetMismatchLatch.countDown();
                            }
                        });
                        try { presetMismatchLatch.await(); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                        return;
                    }

                    // ✅ FIX : sur une vraie erreur TRANSPORT (BT/USB coupé), lancer le
                    // diagnostic avec le contexte complet du deep link (lancerDiagnosticForce)
                    // au lieu de juste toaster. Sans ça, seule la vérification périodique
                    // du tab (STATUS_B) détecte la coupure et relance un diagnostic — mais
                    // SANS connaître woNum/produit/preset/mac, donc SANS jamais relancer
                    // la livraison une fois le registre reconnecté (voir diagnostic()
                    // à 4 arguments dans RegisterConnectionHelper, qui passe null partout).
                    boolean errTransport = false;
                    if (r.data != null) {
                        String classErr = r.data.optString("class", "");
                        String levelErr = r.data.optString("level", "");
                        errTransport = "TRANSPORT".equalsIgnoreCase(classErr)
                            || "TRANSPORT".equalsIgnoreCase(levelErr);
                    }

                    if (errTransport) {
                        android.util.Log.w(TAG, "oneshot/start: erreur TRANSPORT — diagnostic + relance auto");
                        activity.runOnUiThread(() ->
                            activity.toast("⚠️ Registre déconnecté — reconnexion en cours..."));
                        new Thread(() -> new com.pa.lcrdemo.RegisterConnectionHelper(activity)
                            .lancerDiagnosticForce(transportKey, node, fSerialId, woNum,
                                woIdGuid, produit, presetStr, mac,
                                DeepLinkHandler.this)).start();
                    } else {
                        activity.runOnUiThread(() -> {
                            activity.toast("⚠️ Registre non disponible — vérifiez l'état du registre et réessayez");
                            activity.showPage(0);
                        });
                    }
                }
            }
        } catch (Exception e) {
            android.util.Log.e(TAG, "lancerLivraison ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.lancerLivraison", e); } catch (Exception ignored) {}
            logError(fSerialId, woNum, "ONESHOT_EXCEPTION", e.getMessage());
            retournerFieldService(woNum, woIdGuid, "erreur",
                buildErrorJson("ONESHOT_EXCEPTION", e.getMessage()));
        }
    }

    // =========================================================
    // Connexion BT + oneshot/start (fallback si pas de transport actif)
    // =========================================================

    // ✅ AJOUTÉ (20 oct 2026) — au plus une reconnexion directe BT par bon (woNum + woIdGuid) sur 2 minutes,
    // pour ne jamais boucler lancerLivraison → connectBtByMacAndOpenTab → refus → …
    private String reconnexionDirecteCle = null;
    private long reconnexionDirecteMs = 0L;
    // ✅ AJOUTÉ (21 oct 2026) — une seule relance du deep link après réappairage, par WO, sur 120 s.
    private String relanceAppairageCle;
    private long relanceAppairageMs;
    // ✅ AJOUTÉ (21 oct 2026, demande Paul — app totalement fermée, deep link : l'APK démarre puis est renvoyé
    // dans FieldService "systématiquement", log 14:07:46-14:07:50) — l'auto-connect ouvre le socket RFCOMM (OK en 1,1 s)
    // mais la sonde LCP ne reçoit rien 264 ms plus tard ("Registre non trouvé"), la 2e ouverture du socket 1,5 s après
    // est refusée ("read failed, socket might closed or timeout, read ret: -1") → erreur_bt → retour FS en 3,5 s.
    // Même principe que le réappairage : au lieu de renvoyer le chauffeur dans FieldService, on attend puis on relance
    // le deep link depuis le début, UNE seule fois par WO sur 120 s (la 2e passe refait tout le chemin normal).
    private volatile Intent dernierIntentDeepLink;

    // ✅ AJOUTÉ (18 nov 2026, demande Paul — écran simplifié 2) : le chauffeur choisit un AUTRE registre du lien (mot de passe) :
    // la boucle d'attente produit s'arrête et le MÊME deep link est rejoué avec le #série et le node du registre choisi.
    static volatile long abandonBoucleProduitMs = 0L;
    private volatile String registreSubstitueDe = null; // "serial/node" du registre indiqué par le deep link d'origine

    public boolean relancerSurAutreRegistre(String serialChoisi, int nodeChoisi) {
        final Intent it = dernierIntentDeepLink;
        if (it == null || it.getData() == null || serialChoisi == null || serialChoisi.trim().isEmpty()) return false;
        try {
            Uri d = it.getData();
            String ancienSerial = d.getQueryParameter("serialid");
            String ancienNode = d.getQueryParameter("lcrnode");
            Uri.Builder b = d.buildUpon().clearQuery();
            for (String nom : d.getQueryParameterNames()) {
                if ("serialid".equals(nom) || "lcrnode".equals(nom)) continue;
                for (String v : d.getQueryParameters(nom)) b.appendQueryParameter(nom, v);
            }
            b.appendQueryParameter("serialid", serialChoisi.trim());
            b.appendQueryParameter("lcrnode", String.valueOf(nodeChoisi));
            final Intent nouveau = new Intent(Intent.ACTION_VIEW, b.build());
            nouveau.putExtra("registre_substitue_de", (ancienSerial == null ? "?" : ancienSerial) + "/" + (ancienNode == null ? "?" : ancienNode));
            com.pa.lcr.lcp.log.LogBus.api(nodeChoisi, "[REGISTRE-CHANGE] le chauffeur remplace le registre du deep link (" + ancienSerial + "/" + ancienNode
                + ") par " + serialChoisi + "/" + nodeChoisi + " — relance du deep link (chauffeur imputable)");
            abandonBoucleProduitMs = System.currentTimeMillis();
            new Thread(() -> {
                try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
                activity.runOnUiThread(() -> handleDeepLink(nouveau));
            }, "relance-autre-registre").start();
            return true;
        } catch (Exception e) {
            return false;
        }
    }
    private String relanceEchecBtCle;
    private long relanceEchecBtMs;
    private synchronized boolean relanceApresEchecBtAutorisee(String woNum, String woIdGuid) {
        String cle = (woNum == null ? "" : woNum) + "|" + (woIdGuid == null ? "" : woIdGuid);
        long now = System.currentTimeMillis();
        if (cle.equals(relanceEchecBtCle) && (now - relanceEchecBtMs) < 120_000L) return false;
        relanceEchecBtCle = cle;
        relanceEchecBtMs = now;
        return true;
    }

    private boolean relancerApresEchecBt(String woNum, String woIdGuid, int node, String serialId, String raison) {
        final Intent it = dernierIntentDeepLink;
        if (it == null || !relanceApresEchecBtAutorisee(woNum, woIdGuid)) return false;
        try {
            com.pa.lcr.lcp.log.LogBus.api(node, "[BT-RECHERCHE] connexion BT échouée (" + raison
                + ") — pas de retour FieldService : attente puis relance du deep link depuis le début (une seule fois)");
            activity.runOnUiThread(() -> activity.toast("⏳ Connexion BT en cours — nouvelle tentative..."));
            final long debut = System.currentTimeMillis();
            while (System.currentTimeMillis() - debut < 10_000L) {
                try { Thread.sleep(300); } catch (Exception ignored) {}
                if (System.currentTimeMillis() - debut < 3_000L) continue; // laisse le pont BT libérer l'ancien socket
                try {
                    com.pa.lcr.lcp.DeliveryController dc = com.pa.lcr.lcp.RegisterSessionManager.get(activity)
                        .findLiveControllerByNodeAndSerial(node, serialId);
                    if (dc != null && dc.getState() == com.pa.lcr.lcp.DeliveryState.CONNECTED) break;
                } catch (Exception ignored) {}
            }
            com.pa.lcr.lcp.log.LogBus.api(node, "[BT-RECHERCHE] relance du deep link depuis le début (après échec BT, "
                + ((System.currentTimeMillis() - debut) / 1000) + " s d'attente)");
            activity.runOnUiThread(() -> handleDeepLink(it));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private synchronized boolean relanceApresAppairageAutorisee(String woNum, String woIdGuid) {
        String cle = (woNum == null ? "" : woNum) + "|" + (woIdGuid == null ? "" : woIdGuid);
        long now = System.currentTimeMillis();
        if (cle.equals(relanceAppairageCle) && (now - relanceAppairageMs) < 120_000L) return false;
        relanceAppairageCle = cle;
        relanceAppairageMs = now;
        return true;
    }

    private synchronized boolean reconnexionDirecteAutorisee(String woNum, String woIdGuid) {
        String cle = (woNum != null ? woNum : "") + "|" + (woIdGuid != null ? woIdGuid : "");
        long now = System.currentTimeMillis();
        if (cle.equals(reconnexionDirecteCle) && now - reconnexionDirecteMs < 120000L) return false;
        reconnexionDirecteCle = cle;
        reconnexionDirecteMs = now;
        return true;
    }

    private static String sansPrefixeBt(String m) { if (m == null) return null; String r = m.trim(); while (r.toUpperCase(java.util.Locale.ROOT).startsWith("BT:")) r = r.substring(3); return r; }
    private void connectBtByMacAndOpenTab(String btMac, int node, String serialId,
                                           String woNum, String woIdGuid,
                                           String produit, String presetStr) {
        if (btMac == null || btMac.trim().isEmpty()) {
            activity.toast("Deep Link: BT MAC manquant");
            logError(serialId, woNum, "BT_CONNECT", "BT MAC manquant");
            return;
        }
        final String mac = btMac.toUpperCase().trim();

        // ✅ AJOUTÉ (2 sept 2026, demande Paul — "corrige le") — même
        // protection que lancerLivraison(), un seul processus de
        // livraison, pas un chemin protégé et l'autre pas.
        // ❌ RETIRÉ (2 sept 2026, demande Paul — confirmé par log réel
        // nouveau_7.txt) : ce garde-fou causait une boucle infernale
        // (refus -> retournerFieldService() -> finish() -> FieldService
        // renvoie le même deep link -> refus à nouveau), empêchant toute
        // entrée dans l'app. Retiré - la vraie cause du hijacking (Intent
        // jamais consommé) est corrigée séparément dans MainActivity.

        safeExecute(() -> {
            try {
                String transportKey = MediaTransportManager.btKey(mac);
                MediaTransportManager mtm = activity.getMediaTransportManager();
                boolean btDejaConnecte = false;

                if (mtm != null) {
                    TransportIo existing = mtm.getByKey(transportKey);
                    if (existing != null && existing.isOpen()) {
                        btDejaConnecte = true;
                        android.util.Log.i(TAG, "BT déjà connecté: " + mac + " — réutilisation");
                        logEvent(serialId, woNum, DeliveryLogStore.LEVEL_INFO,
                            "BT_REUSE", "BT déjà connecté: " + mac, null);
                    }
                }

                // ✅ Si BT déjà connecté — valider l'état du registre avant tout
                if (btDejaConnecte) {
                    try {
                        String tKey = MediaTransportManager.btKey(mac);
                        com.pa.lcr.lcp.DeliveryController dc =
                            com.pa.lcr.lcp.RegisterSessionManager.get(activity)
                                .getController(tKey, node);

                        if (dc == null) {
                            // ✅ FIX (11 nov 2026, demande Paul — pertes de fluidité) — preuve 11:10:42 : le transport BT
                            // venait d'être ouvert (RFCOMM ouvert, isOpen()) mais aucun controller n'existait encore pour
                            // ce node (session arrêtée « logic only » par le deep link). On le déclarait « zombi » →
                            // btDisconnect() + NOUVEAU RFCOMM vers le même registre pendant que le premier était encore
                            // ouvert → « read failed », « Queued timeout », rc=0x23. Un transport OUVERT sans controller
                            // n'est pas un zombi : on recrée le controller sur le lien existant, sans rien fermer.
                            com.pa.lcr.lcp.DeliveryController dcRecree = null;
                            try {
                                dcRecree = com.pa.lcr.lcp.RegisterSessionManager.get(activity)
                                    .resolveOrCreateForNodeOnTransport(node, 255, tKey);
                            } catch (Exception ignoredRc) {}
                            if (dcRecree != null) {
                                android.util.Log.i(TAG, "BT ouvert sans controller — controller recréé sur le lien existant (aucune fermeture)");
                                try { com.pa.lcr.lcp.log.LogBus.api(node, "[BT-RECHERCHE] lien BT ouvert sans session — session recréée sur le même lien (pas de 2e connexion RFCOMM)"); } catch (Exception ignoredLb) {}
                                dc = dcRecree;
                            } else {
                                // Controller absent — BT zombi
                                android.util.Log.w(TAG, "BT zombi — controller absent, restart BT");
                                activity.btDisconnect();
                                try { Thread.sleep(1500); } catch (Exception ignored) {}
                                btDejaConnecte = false; // forcer reconnexion
                            }
                        }
                        if (dc != null) {
                            // Lire l'état du registre via tickSnapshot
                            com.pa.lcr.lcp.ApiResult snap = dc.api_tickSnapshot();
                            int delCode = (snap != null && snap.data != null)
                                ? snap.data.optInt("delCode", 0) : 0;
                            boolean deliveryActive = (delCode & 0x0008) != 0;
                            boolean ticketPending  = (delCode & 0x0001) != 0;

                            if (deliveryActive) {
                                // Livraison active sur le registre
                                ActiveDeliveryStore ads = new ActiveDeliveryStore(activity);
                                ActiveDeliveryStore.ActiveDelivery active = ads.load();
                                if (active != null && woNum != null && woNum.equals(active.woNum)) {
                                    // Même WO — déjà géré dans handleDeepLink, ne devrait pas arriver ici
                                    android.util.Log.i(TAG, "Livraison active même WO — reprise tab");
                                } else {
                                    // WO différent ou inconnu — bloquer
                                    String activeWo = (active != null) ? active.woNum : "inconnue";
                                    android.util.Log.w(TAG, "Registre: livraison active " + activeWo
                                        + " — impossible de démarrer " + woNum);
                                    final String fActiveWo = activeWo;
                                    activity.runOnUiThread(() ->
                                        activity.toast("⚠️ Livraison " + fActiveWo
                                            + " active sur le registre — terminez-la d'abord"));
                                    retournerFieldService(woNum, woIdGuid, "erreur_livraison_en_cours",
                                        buildErrorJson("DELIVERY_IN_PROGRESS",
                                            "Livraison " + fActiveWo + " active sur le registre"));
                                    return;
                                }
                            } else if (ticketPending) {
                                // Ticket pending seulement — impression en attente
                                // Le registre permet de démarrer une nouvelle livraison
                                // On laisse passer — juste loguer
                                android.util.Log.i(TAG, "Ticket pending détecté — démarrage nouvelle livraison quand même");
                            } else {
                                // Registre idle — vérifier si le controller répond (zombi?)
                                com.pa.lcr.lcp.ApiResult statusCheck = dc.api_tickSnapshot();
                                if (statusCheck == null) {
                                    android.util.Log.w(TAG, "Registre zombi — pas de réponse");
                                    activity.runOnUiThread(() ->
                                        activity.toast("⚠️ Registre ne répond pas — utilisez Résoudre (A) dans le tab"));
                                }
                            }
                        }
                    } catch (Exception e) {
                        android.util.Log.w(TAG, "Validation état registre ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.Validation", e); } catch (Exception ignored) {}
                        // BT zombi probable — restart
                        android.util.Log.w(TAG, "Possible BT zombi — restart BT");
                        activity.btDisconnect();
                        try { Thread.sleep(1500); } catch (Exception ignored) {}
                        btDejaConnecte = false;
                    }
                }

                if (!btDejaConnecte) {
                    android.bluetooth.BluetoothAdapter btAdapter = activity.getBtAdapter();
                    String lastMac = activity.getLastBtMac();
                    if (lastMac != null && !lastMac.equalsIgnoreCase(mac)) {
                        android.util.Log.i(TAG, "BT différent — déconnexion: " + lastMac);
                        activity.btDisconnect();
                        try { Thread.sleep(500); } catch (Exception ignored) {}
                    }

                    try { if (btAdapter != null) btAdapter.cancelDiscovery(); }
                    catch (Exception ignored) {}

                    BluetoothDevice dev = btAdapter.getRemoteDevice(mac);
                    BluetoothSocket s;
                    try {
                        s = dev.createInsecureRfcommSocketToServiceRecord(SPP_UUID);
                    } catch (Exception e) {
                        s = dev.createRfcommSocketToServiceRecord(SPP_UUID);
                    }
                    s.connect();

                    InputStream  btIn  = s.getInputStream();
                    OutputStream btOut = s.getOutputStream();
                    activity.onBtConnectedFromDeepLink(s, btIn, btOut, mac);

                    android.util.Log.i(TAG, "BT connecté: " + mac);
                    logEvent(serialId, woNum, DeliveryLogStore.LEVEL_INFO,
                        "BT_CONNECT", "BT connecté: " + mac, null);
                }

                try {
                    MultiRegisterApiFacadeImpl facadeVal =
                        new MultiRegisterApiFacadeImpl(activity);
                    com.pa.lcr.lcp.ApiResult rv = facadeVal.api_registerValidate(
                        woNum, node, null, serialId, null, null, "bt", mac);
                    android.util.Log.i(TAG, "register/validate: code=" + rv.code + " msg=" + rv.msg);

                    if (rv.code != 1) {
                        android.util.Log.w(TAG, "Registre invalide — tentative auto-connect");
                        MultiRegisterApiFacadeImpl facadeAuto =
                            new MultiRegisterApiFacadeImpl(activity);
                        com.pa.lcr.lcp.ApiResult ra =
                            facadeAuto.api_registerConnectAuto(serialId, node,
                                (mac != null && !mac.trim().isEmpty()) ? mac.trim() : null);
                        android.util.Log.i(TAG, "register/connect-auto: code=" + ra.code + " msg=" + ra.msg);

                        if (ra.code != 1) {
                            logError(serialId, woNum, "REGISTER_INVALID",
                                "Registre invalide: " + rv.msg);

                            // ✅ Mauvais registre — anomalie opérationnelle
                            // Le chauffeur doit aviser le répartiteur
                            final String fSerialConnecte = ra.data != null
                                ? ra.data.optString("serial_id", "inconnu") : "inconnu";
                            final String fSerialAttendu  = serialId != null ? serialId : "inconnu";
                            final int    fNodeAttendu    = node;
                            final String fWoNumI         = woNum;

                            activity.runOnUiThread(() -> {
                                android.app.AlertDialog.Builder dlg =
                                    new android.app.AlertDialog.Builder(activity);
                                dlg.setTitle("⚠️ Mauvais registre détecté");
                                dlg.setMessage(
                                    "Le registre connecté ne correspond pas au bon de travail.\n\n"
                                    + "Attendu  : serial=" + fSerialAttendu
                                        + " · node=" + fNodeAttendu + "\n"
                                    + "Connecté : serial=" + fSerialConnecte + "\n\n"
                                    + "AVISEZ LE RÉPARTITEUR avant de continuer.\n\n"
                                    + "Il se peut que le camion soit équipé du mauvais registre "
                                    + "ou que la configuration du bon de travail soit incorrecte.");
                                dlg.setPositiveButton("J'ai avisé le répartiteur", (d, w) -> {
                                    // Le chauffeur confirme — rester dans l'APK
                                    activity.showPage(0);
                                });
                                dlg.setNegativeButton("Annuler", null);
                                dlg.setCancelable(false); // Force la lecture du message
                                dlg.show();
                            });
                            return;
                        }
                    }
                    logEvent(serialId, woNum, DeliveryLogStore.LEVEL_INFO,
                        "REGISTER_OK", "Registre validé node=" + node, null);
                } catch (Exception e) {
                    android.util.Log.w(TAG, "register/validate ERR (ignoré): " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.register", e); } catch (Exception ignored) {}
                }

                final String fProduit      = produit;
                final String fPreset       = presetStr;
                final String fWoNum        = woNum;
                final String fWoIdGuid     = woIdGuid;
                final String fSerialId     = serialId != null ? serialId : "";
                final String fTransportKey = transportKey;

                activity.runOnUiThread(() -> {
                    try {
                        activity.onConfigureMediaActivated(fTransportKey, "DEEPLINK");
                        // ✅ Détection isLc3 centralisée — même mécanisme partagé.
                        activity.upsertRegisterTabFromScan(fTransportKey, node, 255, fSerialId, true,
                                activity.resolveIsLc3(fTransportKey, node));
                        activity.getUiHandler().postDelayed(() -> {
                            try {
                                String   mediaShort = activity.mediaShortFromTransportKey(fTransportKey);
                                String   tabKey     = activity.tabKeyOf(mediaShort, node, fSerialId);
                                Fragment f          = activity.getSupportFragmentManager()
                                                              .findFragmentByTag("regtab_" + tabKey);
                                if (f instanceof RegisterTabFragment) {
                                    // ✅ CORRIGÉ (28 août 2026, même correctif
                                    // que le premier point d'appel plus haut)
                                    // — même trou, même cause.
                                    ((RegisterTabFragment) f).prefillFromDeepLink(
                                        fWoNum, fWoIdGuid, fProduit, fPreset);
                                }
                            } catch (Exception ignored) {}
                        }, 800);
                        activity.refreshAllTabsMediaStatus();
                        activity.showPage(0);
                        activity.updateBtStatusText("BT : CONNECTED — " + mac + " (FS)");
                    } catch (Exception ignored) {}
                });

                int    product = 1;
                double preset  = 0.0;
                boolean produitEstNumerique2 = false;
                try { product = Integer.parseInt(produit); produitEstNumerique2 = true; } catch (Exception ignored) {}
                if (!produitEstNumerique2 && produit != null && !produit.trim().isEmpty()) {
                    try {
                        com.pa.lcr.lcp.storage.RegisterProductStore prodStoreArm3 =
                            new com.pa.lcr.lcp.storage.RegisterProductStore(activity);
                        com.pa.lcr.lcp.storage.RegisterProductStore.Row rowParNom2 =
                            prodStoreArm3.findByName(serialId, produit.trim());
                        if (rowParNom2 != null) {
                            product = rowParNom2.noteIdx;
                            android.util.Log.i(TAG, "connectBtByMacAndOpenTab: produit texte \"" + produit
                                + "\" résolu vers noteIdx=" + product);
                        }
                    } catch (Exception e) {
                        android.util.Log.w(TAG, "connectBtByMacAndOpenTab: résolution produit par nom ERR (non-bloquant): " + e.getMessage());
                    }
                }
                try { preset  = Double.parseDouble(presetStr); } catch (Exception ignored) {}

                final int    fProduct = product;
                final double fPresetD = preset;

                boolean ready = false;
                for (int i = 0; i < 10; i++) {
                    try { Thread.sleep(500); } catch (Exception ignored) {}
                    try {
                        MediaTransportManager mtm2 = activity.getMediaTransportManager();
                        if (mtm2 != null) {
                            TransportIo io = mtm2.getByKey(transportKey);
                            if (io != null && io.isOpen()) { ready = true; break; }
                        }
                    } catch (Exception ignored) {}
                }

                if (ready) {
                    // ✅ FIX (4 août 2026, demande Paul : "ça devrait être le
                    // transport au complet, pas juste USB — BT, TCP, autres")
                    // — même bug que lancerLivraison() : refreshAllTabsMediaStatus()
                    // (ligne ~1074, juste après upsertRegisterTabFromScan) tournait
                    // avant que ce transport soit confirmé réellement ouvert, quel
                    // qu'il soit (BT ici, mais le même code sert aussi TCP/USB
                    // selon transportKey). Rafraîchi maintenant qu'on SAIT que
                    // c'est prêt.
                    activity.runOnUiThread(activity::refreshAllTabsMediaStatus);

                    // ✅ Bloquer si un poll est déjà actif
                    if (!activePolls.isEmpty()) {
                        android.util.Log.w(TAG, "connectBt: poll déjà actif — ignoré");
                        activity.runOnUiThread(() -> activity.toast("↩️ Livraison déjà en cours"));
                        return;
                    }

                    // ✅ (4 août 2026, demande Paul) — même garde qu'ailleurs : ce
                    // chemin crée systématiquement le tab juste au-dessus
                    // (upsertRegisterTabFromScan) — donc quasi toujours un tab
                    // neuf. Attendre la fin du scan auto produits avant de
                    // démarrer, best-effort, max 10s.
                    try {
                        String mediaShortWait = activity.mediaShortFromTransportKey(transportKey);
                        String tabKeyWait = activity.tabKeyOf(mediaShortWait, node, fSerialId);
                        boolean scanTermine = false;
                        for (int i = 0; i < 20; i++) {
                            Fragment fw = activity.getSupportFragmentManager()
                                .findFragmentByTag("regtab_" + tabKeyWait);
                            if (!(fw instanceof RegisterTabFragment)
                                    || !((RegisterTabFragment) fw).isAutoProductScanBusy()) {
                                scanTermine = true;
                                break;
                            }
                            try { Thread.sleep(500); } catch (Exception ignored) {}
                        }
                        android.util.Log.i(TAG, "connectBt: attente scan auto produits — "
                            + (scanTermine ? "terminé" : "timeout 10s, poursuite quand même"));
                    } catch (Exception ignored) {}

                    // Porte d'armement (14 oct 2026) : init 7 étapes + produit validé AVANT d'armer.
                    if (porteArmementRepli(fTransportKey, node, serialId, woNum, woIdGuid) == null) return;

                    try {
                        // ✅ CORRIGÉ (2 sept 2026, demande Paul) — même
                        // correction que lancerLivraison() :
                        // api_readTicketNo23Frais() masquait l'échec via
                        // son repli horodatage intégré. Utilise
                        // api_readSaleNumberRaw() (vraie lecture, sans
                        // repli). Pas de repli ticket_number ici — ce
                        // chemin crée systématiquement un tab neuf, sans
                        // historique de ticket connu.
                        try {
                            com.pa.lcr.lcp.DeliveryController controllerPreArm2 =
                                com.pa.lcr.lcp.RegisterSessionManager.get(activity).getController(fTransportKey, node);
                            String saleRaw2 = lireSaleNumberAvecAttente(controllerPreArm2, node, "connectBtByMacAndOpenTab");
                            boolean saleOk2 = saleRaw2 != null && !saleRaw2.trim().isEmpty() && !"0".equals(saleRaw2.trim());
                            if (!saleOk2) {
                                android.util.Log.w(TAG, "connectBtByMacAndOpenTab: REFUS armement — sale_number non lisible");
                                logError(serialId, woNum, "SALE_NUMBER_INDISPONIBLE",
                                    "sale_number non lisible sur le registre avant armement");
                                retournerFieldService(woNum, woIdGuid, "erreur_sale_number_indisponible",
                                    buildErrorJson("SALE_NUMBER_INDISPONIBLE",
                                        "Impossible de lire sale_number sur le registre — armement refusé"));
                                return;
                            }
                        } catch (Exception ePreArm2) {
                            android.util.Log.w(TAG, "connectBtByMacAndOpenTab: REFUS armement — vérification sale_number ERR: " + ePreArm2.getMessage());
                            retournerFieldService(woNum, woIdGuid, "erreur_sale_number_indisponible",
                                buildErrorJson("SALE_NUMBER_INDISPONIBLE", "Vérification sale_number a échoué"));
                            return;
                        }

                        MultiRegisterApiFacadeImpl facade =
                            new MultiRegisterApiFacadeImpl(activity);
                        // ✅ AJOUTÉ (2 sept 2026, en revérifiant au complet
                        // comme demandé) — ce chemin n'avait PAS le
                        // drapeau armementEnCoursParCetteSession posé pour
                        // lancerLivraison() — même course possible ici,
                        // jamais couverte. Récupère le fragment (créé plus
                        // haut par upsertRegisterTabFromScan) et pose le
                        // même drapeau, avec le même filet de sécurité
                        // temporel (30s).
                        RegisterTabFragment tabArmRef2 = null;
                        try {
                            String mediaShortArm2 = activity.mediaShortFromTransportKey(fTransportKey);
                            String tabKeyArm2 = activity.tabKeyOf(mediaShortArm2, node, serialId);
                            Fragment fArm2 = activity.getSupportFragmentManager()
                                .findFragmentByTag("regtab_" + tabKeyArm2);
                            if (fArm2 instanceof RegisterTabFragment) {
                                tabArmRef2 = (RegisterTabFragment) fArm2;
                            }
                        } catch (Exception ignoredArm2) {}
                        if (tabArmRef2 != null) {
                            tabArmRef2.armementEnCoursParCetteSession = true;
                            tabArmRef2.armementEnCoursSource = "DEEPLINK";
                            final RegisterTabFragment tabArmRef2Final = tabArmRef2;
                            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                                tabArmRef2Final.armementEnCoursParCetteSession = false;
                                tabArmRef2Final.armementEnCoursSource = null;
                            }, 30000);
                        }
                        final RegisterTabFragment tabArmRef2ForFinally = tabArmRef2;
                        com.pa.lcr.lcp.ApiResult r = facade.api_deliveryOneShotStart(
                            node, 255, woNum, fProduct, fPresetD, null, "bt", mac);

                        android.util.Log.i(TAG,
                            "oneshot/start: code=" + r.code + " msg=" + r.msg);

                        // ✅ AJOUTÉ (2 sept 2026, demande Paul — "il faut
                        // que ça se rende dans la bd locale et les
                        // fichiers json... on veut reconstruire la
                        // livraison si on redémarre l'application ou si
                        // on a arrive sur une bd vierge") — trouvé : ce
                        // chemin d'armement (connectBtByMacAndOpenTab)
                        // armait le registre mais n'écrivait JAMAIS en
                        // BD/JSON locale — aucun filet de sécurité
                        // initial, contrairement à lancerLivraison().
                        // Même patron exact, job_id généré ici puisque ce
                        // chemin n'en avait jamais eu.
                        try {
                            // ✅ CORRIGÉ (13 oct 2026, demande Paul — "qu'il y ait qu'un
                            // processus"). Confirmé par la BD du 13 oct 17:20 : cette ligne
                            // portait un jobId ALÉATOIRE (26b934a6, ticket 338) alors que
                            // api_deliveryOneShotStart() venait de créer SON jobId (9c2f26e1,
                            // celui du vrai suivi, ticket 339) — la ligne d'ici ne se
                            // finalisait jamais (orpheline) et détournait les deep links
                            // suivants. Un seul jobId maintenant : celui de l'armement ; et
                            // aucune ligne si l'armement a échoué (rien n'est armé).
                            String jobIdConnect = (r.code == 1 && r.data != null)
                                ? r.data.optString("jobId", "") : "";
                            if (jobIdConnect == null || jobIdConnect.isEmpty()) {
                                throw new IllegalStateException("armement non réussi (code=" + r.code
                                    + ") — aucune ligne RUNNING_FLOWING écrite");
                            }
                            String ticketArmConnect = "";
                            try {
                                com.pa.lcr.lcp.DeliveryController controllerConnect =
                                    com.pa.lcr.lcp.RegisterSessionManager.get(activity).getController(fTransportKey, node);
                                if (controllerConnect != null) {
                                    // ✅ CORRIGÉ (2 sept 2026, demande Paul —
                                    // même règle que les autres chemins :
                                    // impression obligatoire → attendre la
                                    // fin ; sinon → sale_number sert de
                                    // ticket_number, immédiatement.
                                    boolean impressionObligatoireConnect = !controllerConnect.api_isTicketRequiredNeverPrint();
                                    if (!impressionObligatoireConnect) {
                                        String saleFallbackConnect = controllerConnect.api_readSaleNumberRaw();
                                        if (saleFallbackConnect != null && !saleFallbackConnect.trim().isEmpty() && !"0".equals(saleFallbackConnect.trim())) {
                                            ticketArmConnect = saleFallbackConnect.trim();
                                        }
                                    }
                                }
                            } catch (Exception ignored) {}
                            String descConnect = "";
                            String codeConnect = "";
                            int typeConnect = -1;
                            try {
                                com.pa.lcr.lcp.storage.RegisterProductStore prodStoreConnect =
                                    new com.pa.lcr.lcp.storage.RegisterProductStore(activity);
                                java.util.List<com.pa.lcr.lcp.storage.RegisterProductStore.Row> lignesConnect =
                                    prodStoreConnect.getAll(serialId, node);
                                if (lignesConnect.isEmpty()) lignesConnect = prodStoreConnect.getAll(serialId);
                                for (com.pa.lcr.lcp.storage.RegisterProductStore.Row ligneConnect : lignesConnect) {
                                    if (ligneConnect.noteIdx == fProduct) {
                                        descConnect = ligneConnect.description;
                                        codeConnect = ligneConnect.productCode;
                                        typeConnect = ligneConnect.productType;
                                        break;
                                    }
                                }
                            } catch (Exception ignored) {}
                            String[] guidsConnect = guidsLivraison(jobIdConnect, woNum, tabArmRef2ForFinally);
                            android.content.ContentValues cvConnect =
                                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.construireLivraisonComplete(
                                    jobIdConnect, woNum, fWoIdGuid, ticketArmConnect, ticketArmConnect,
                                    0.0, 0.0, serialId, node, mac != null ? mac : "",
                                    fProduct, descConnect, codeConnect, typeConnect, fPresetD,
                                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_ORIGINAL,
                                    "RUNNING_FLOWING",
                                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING,
                                    "{\"status\":\"RUNNING_FLOWING\",\"job_id\":\"" + jobIdConnect + "\"}",
                                    guidsConnect[0], guidsConnect[1]);
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbConnect =
                                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(activity);
                            try {
                                dbConnect.upsertByJobId(cvConnect);
                            } finally {
                                try { dbConnect.close(); } catch (Exception ignored) {}
                            }
                            org.json.JSONObject jsonConnect =
                                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.construireJsonLivraisonComplet(
                                    jobIdConnect, woNum, fWoIdGuid, ticketArmConnect, ticketArmConnect,
                                    0.0, 0.0, serialId, node, mac != null ? mac : "",
                                    fProduct, descConnect, codeConnect, typeConnect, fPresetD,
                                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_ORIGINAL,
                                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING,
                                    "{\"status\":\"RUNNING_FLOWING\",\"job_id\":\"" + jobIdConnect + "\"}",
                                    guidsConnect[0], guidsConnect[1]);
                            com.pa.lcr.lcp.storage.LocalDeliveryBackup.backupDeliveryAsync(
                                activity.getApplicationContext(), woNum, jobIdConnect, jsonConnect);
                            android.util.Log.i(TAG, "connectBtByMacAndOpenTab: livraison enregistrée dès l'armement — jobId=" + jobIdConnect);
                        } catch (Exception e) {
                            android.util.Log.w(TAG, "connectBtByMacAndOpenTab: backup armement ERR (non-bloquant): " + e.getMessage());
                        } finally {
                            if (tabArmRef2ForFinally != null) {
                                tabArmRef2ForFinally.armementEnCoursParCetteSession = false;
                                tabArmRef2ForFinally.armementEnCoursSource = null;
                            }
                        }

                        if (r.code == 1) {
                            String jobId = (r.data != null)
                                ? r.data.optString("jobId", null) : null;

                            logEvent(fSerialId, woNum, DeliveryLogStore.LEVEL_INFO,
                                "ONESHOT_START", "ARMED jobId=" + jobId, null);

                            if (jobId != null && !jobId.isEmpty()) {
                                android.util.Log.i(TAG, "Poll démarré — jobId=" + jobId);
                                activity.runOnUiThread(() ->
                                    activity.toast("📦 Livraison démarrée — " + woNum));
                                pollJobUntilDone(jobId, node, woNum, woIdGuid, fSerialId, mac, true);
                            } else {
                                android.util.Log.w(TAG, "oneshot/start: jobId absent");
                                activity.runOnUiThread(() ->
                                    activity.toast("📦 Livraison démarrée (sans jobId) — " + woNum));
                            }
                        } else {
                            android.util.Log.w(TAG, "oneshot/start code=0: " + r.msg);
                            logEvent(fSerialId, woNum, DeliveryLogStore.LEVEL_WARN,
                                "ONESHOT_ERROR", r.msg,
                                r.data != null ? r.data.toString() : null);
                    logError(fSerialId != null ? fSerialId : "",
                        fWoNum != null ? fWoNum : "",
                        "REGISTER_NOT_AVAILABLE",
                        "Registre non disponible oneshot/start dans connectBtByMac");
                            // Rester dans l'APK — pas de finish() pour éviter bounce FSM
                            activity.runOnUiThread(() -> {
                                activity.toast("⚠️ Registre non disponible — vérifiez l'état du registre et réessayez");
                                activity.showPage(0);
                            });
                        }

                    } catch (Exception e) {
                        android.util.Log.e(TAG, "oneshot/start ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.oneshot", e); } catch (Exception ignored) {}
                        logError(fSerialId, woNum, "ONESHOT_EXCEPTION", e.getMessage());
                        retournerFieldService(woNum, woIdGuid, "erreur",
                            buildErrorJson("ONESHOT_EXCEPTION", e.getMessage()));
                    }
                } else {
                    android.util.Log.w(TAG, "Média non prêt après 5s");
                    logError(fSerialId != null ? fSerialId : serialId,
                        woNum, "BT_NOT_READY", "BT non prêt après 5s dans connectBtByMac");
                    activity.runOnUiThread(() -> activity.toast("BT non prêt — réessayez"));
                new Thread(() -> new com.pa.lcrdemo.RegisterConnectionHelper(activity)
                    .lancerDiagnosticForce("", node, serialId != null ? serialId : "", woNum,
                        woIdGuid, produit, presetStr, mac,
                        DeepLinkHandler.this)).start();
                    logError(fSerialId, woNum, "MEDIA_NOT_READY", "Média non prêt après 5s");
                    retournerFieldService(woNum, woIdGuid, "erreur_media",
                        buildErrorJson("MEDIA_NOT_READY", "Média non prêt après 5s"));
                }

            } catch (Exception e) {
                android.util.Log.e(TAG, "BT connect ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.BT", e); } catch (Exception ignored) {}
                logError(serialId != null ? serialId : "", woNum, "BT_CONNECT_ERROR", e.getMessage());
                if (relancerApresEchecBt(woNum, woIdGuid, node, serialId != null ? serialId : "", String.valueOf(e.getMessage()))) return;
                activity.runOnUiThread(() -> activity.toast("BT ERR: " + e.getMessage()));
                retournerFieldService(woNum, woIdGuid, "erreur_bt",
                    buildErrorJson("BT_CONNECT_ERROR", e.getMessage()));
            }
        });
    }

    // ✅ Guard anti-double poll — un seul poll par jobId
    private static final java.util.Set<String> activePolls =
        java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    // ✅ AJOUTÉ (2 sept 2026, demande Paul — "il faut respecter le
    // processus de livraison c'pas compliqué") — trouvé : la récupération
    // (tenterRecuperationRunningFlowing) s'était déclenchée pour une
    // livraison que CETTE MÊME SESSION suivait déjà activement via
    // pollJobUntilDone() (le vrai suivi, depuis son propre armement) —
    // deux mécanismes différents pour la même livraison, en parallèle.
    // La récupération ne sert que pour un vrai état perdu (crash,
    // BD vierge) — jamais pour une livraison déjà suivie normalement.
    public static boolean isPollActif() {
        return !activePolls.isEmpty();
    }

    // ❌ RETIRÉ (4 sept 2026, demande Paul — "as-tu retiré tes changements
    // pour rétablir comme avant") — le garde-fou des 60 secondes
    // (derniereFinLivraisonParWo/marquerLivraisonTerminee/
    // armementRecentRefuse) avait déjà été retiré de ses 3 points d'appel
    // le 2 sept (confirmé être la vraie cause d'une boucle infernale,
    // pas sa solution — voir historique git). Les fonctions elles-mêmes
    // restaient, code mort : marquerLivraisonTerminee() était encore
    // appelée à 2 endroits sans jamais être consultée par
    // armementRecentRefuse() (elle-même jamais appelée nulle part).
    // Toute la structure retirée proprement.

    // 🪦 CODE MORT — CANDIDAT (4 sept 2026, demande Paul — "marque-les
    // comme mort, on fera une tâche de repérage systématique de tout le
    // code mort de l'apk plus tard, associer les fonctions/méthodes pour
    // voir ce qui est utilisé ou pas") — armementRecentRefuse() n'est
    // JAMAIS appelée nulle part (retirée de ses 3 points d'appel le
    // 2 sept, confirmée être la vraie cause d'une boucle infernale, pas
    // sa solution). marquerLivraisonTerminee() est encore appelée à 2
    // endroits (DeepLinkHandler ligne ~2876, RegisterTabFragment ligne
    // ~4682), mais son seul effet (remplir derniereFinLivraisonParWo)
    // n'est plus jamais consulté par personne. Restaurées ici (pas
    // supprimées) pour ne pas casser la compilation des 2 appels
    // existants — à retirer ensemble (fonctions + appels) lors de la
    // vraie tâche de nettoyage.
    private static final java.util.Map<String, Long> derniereFinLivraisonParWo =
        java.util.Collections.synchronizedMap(new java.util.HashMap<>());
    private static final long FENETRE_REFUS_REARMEMENT_MS = 60000;

    public static void marquerLivraisonTerminee(String woNum) {
        if (woNum != null && !woNum.isEmpty()) {
            derniereFinLivraisonParWo.put(woNum, System.currentTimeMillis());
        }
    }

    public static boolean armementRecentRefuse(String woNum) {
        if (woNum == null || woNum.isEmpty()) return false;
        Long derniereFin = derniereFinLivraisonParWo.get(woNum);
        if (derniereFin == null) return false;
        return (System.currentTimeMillis() - derniereFin) < FENETRE_REFUS_REARMEMENT_MS;
    }

    // ✅ AJOUTÉ (27 août 2026, demande Paul — "je veux avoir en bd chaque
    // livraison qui a toi le ticket_number ou le sales_number, je ne
    // comprends pas pourquoi j'ai une contrainte") — logEvent()/logError()
    // utilisaient woNum comme ticket_no pour openAttemptAsync(), mais
    // delivery_summary est re-clée sous le VRAI ticket_no par
    // logDeliveryEnd() dès qu'il est connu (voir ticketNoReel). La ligne
    // sous woNum n'existe alors plus → contrainte FOREIGN KEY échoue à
    // chaque logEvent()/logError() suivant. Ce cache retient le dernier
    // ticket_no réel vu par pollJobUntilDone() (qui l'obtient déjà via
    // api_deliveryJobGet()), clé par serialId+"|"+woNum — jamais par
    // serialId seul, car un nouveau woNum arrive à chaque livraison FSM.
    private static final java.util.Map<String, String> lastKnownTicketNo =
        new java.util.concurrent.ConcurrentHashMap<>();

    private static String ticketCacheKey(String serialId, String woNum) {
        return (serialId != null ? serialId : "") + "|" + (woNum != null ? woNum : "");
    }

    // =========================================================
    // Poll état livraison
    // =========================================================

    // ✅ AJOUTÉ (8 sept 2026, demande Paul — "récupérer le coup") —
    // point d'entrée public pour reprendre un job dont l'armement a
    // réussi (ActiveDeliveryStore.status=STARTED, jobId valide) mais dont
    // le suivi (pollJobUntilDone) ne s'est jamais rendu jusqu'au vrai
    // CMD_RUN — confirmé possible via le rejet silencieux de
    // safeExecute() ci-dessus. freshStart=false : l'état réel n'est PAS
    // supposé, il est vérifié avant d'agir (contrairement à l'armement
    // initial, où freshStart=true est sûr puisqu'on vient tout juste
    // d'armer nous-mêmes).
    public void reprendreLivraisonEnAttente(String jobId, int node, String woNum,
                                             String woIdGuid, String serialId, String mac) {
        if (isPollActif(jobId)) return; // déjà en cours de suivi — rien à faire
        android.util.Log.i(TAG, "reprendreLivraisonEnAttente: relance pollJobUntilDone pour jobId=" + jobId);
        pollJobUntilDone(jobId, node, woNum, woIdGuid, serialId, mac, false);
    }

    public boolean isPollActif(String jobId) {
        return jobId != null && activePolls.contains(jobId);
    }

    private void pollJobUntilDone(String jobId, int node, String woNum,
                                   String woIdGuid, String serialId, String mac) {
        pollJobUntilDone(jobId, node, woNum, woIdGuid, serialId, mac, false);
    }

    // ✅ AJOUTÉ (28 août 2026, demande Paul — "avant je n'avais pas de
    // connected ready avant entre deux running_flowing... fait donc ça"
    // — réduire le délai de 5.7s mesuré entre ARMED et le vrai CMD_RUN) —
    // freshStart=true : appelé juste après un armement RÉUSSI (oneshot/
    // start), où l'on SAIT avec certitude que l'état est CONNECTED
    // (ARMED, pas encore RUN) et qu'il n'y a pas de ticket pending — les
    // 2 lectures api_deliveryJobGet() qui vérifiaient ça (chacune une
    // vraie communication LCP) sont sautées, direct vers CONTINUE.
    // freshStart=false (par défaut, voir overload ci-dessus) : chemin de
    // reprise après crash (ActiveDeliveryStore), où l'état RÉEL est
    // inconnu — garde les vérifications complètes.
    private void pollJobUntilDone(String jobId, int node, String woNum,
                                   String woIdGuid, String serialId, String mac,
                                   boolean freshStart) {
        // ✅ Anti-double poll — si ce jobId est déjà en cours de poll, ignorer
        if (!activePolls.add(jobId)) {
            // ✅ CORRIGÉ (22 sept 2026, demande Paul — ticket 263,
            // apr-5004515, terminé par FILET-CONNECTED au lieu du vrai
            // suivi, aucune preuve possible dans Support pour savoir
            // pourquoi) — ce garde-fou n'écrivait qu'en logcat, jamais
            // dans Support. Si pollJobUntilDone est un jour rejeté ici
            // pour ce même job, la prochaine fois qu'un cas similaire se
            // produit, Support aura la preuve au lieu de rien.
            android.util.Log.w(TAG, "pollJobUntilDone: déjà actif pour jobId=" + jobId + " — ignoré");
            try { com.pa.lcr.lcp.log.LogBus.api(node, "[POLL-REJETÉ] pollJobUntilDone déjà actif pour jobId="
                + jobId + " — nouvel appel ignoré, wo=" + woNum); } catch (Exception ignoredLogPoll) {}
            return;
        }

        // ✅ Déterminer le transportKey correct — BT ou USB
        // mac peut contenir un BT MAC ("00:01:95:87:72:A1") ou directement "USB"
        final String transportKey;
        if (mac != null && mac.toUpperCase().startsWith("USB")) {
            transportKey = MediaTransportManager.KEY_USB; // USB
        } else if (mac != null && mac.contains(":")) {
            transportKey = MediaTransportManager.btKey(mac); // BT:XX:XX:XX
        } else {
            transportKey = mac != null ? mac : "";
        }
        // ✅ Persister la livraison courante avec status STARTED
        try {
            ActiveDeliveryStore ads = new ActiveDeliveryStore(activity);
            ActiveDeliveryStore.ActiveDelivery existing = ads.load();
            int produitSave = (existing != null) ? existing.produit : 1;
            double presetSave = (existing != null) ? existing.preset : 0.0;
            ads.save(woNum, woIdGuid, jobId, mac, node, serialId,
                produitSave, presetSave, "STARTED");
        } catch (Exception e) {
            // ✅ FIX (4 août 2026, demande Paul) — même risque que la sauvegarde
            // PENDING plus haut : si ceci échoue, ActiveDeliveryStore reste
            // désynchronisé (status resté PENDING alors que la livraison a
            // réellement démarré), sans aucune trace.
            com.pa.lcr.lcp.log.LogBus.err(node, "DeepLinkHandler.ActiveDeliveryStore.save[STARTED]", e);
        }

        boolean planifie = safeExecute(() -> {
            try {
                final boolean[] deliveryDone = {false};

                boolean hasSeenFlowing = false;
                boolean terminateSent  = false;
                String  lastState      = "";
                // ✅ AJOUTÉ (22 sept 2026, demande Paul — Couche 1,
                // empêcher le suivi de se perdre sur un seul
                // state=null transitoire) — confirmé suspect pour le
                // ticket 263/apr-5004515 : "state=null" faisait sortir
                // la boucle IMMÉDIATEMENT et pour toujours, sans jamais
                // réessayer. Exige maintenant plusieurs lectures null
                // CONSÉCUTIVES avant d'abandonner — une seule lecture
                // transitoire (reconnexion, tick manqué) ne suffit plus
                // à perdre le suivi pour de bon.
                int consecutiveNullState = 0;

                // ✅ Lire ticket# au démarrage pour détecter changement ultérieur
                String ticketNoAtStartTmp = "";
                try {
                    MultiRegisterApiFacadeImpl facadeT =
                        new MultiRegisterApiFacadeImpl(activity);
                    com.pa.lcr.lcp.ApiResult tickSnap = facadeT.api_deliveryJobGet(jobId);
                    if (tickSnap != null && tickSnap.data != null)
                        ticketNoAtStartTmp = tickSnap.data.optString("ticket_no", "");
                } catch (Exception ignored) {}
                final String ticketNoAtStart = ticketNoAtStartTmp;
                if (!ticketNoAtStart.isEmpty()) {
                    lastKnownTicketNo.put(ticketCacheKey(serialId, woNum), ticketNoAtStart);
                }

                // ✅ Délai avant premier continue — USB est plus lent que BT
                if (transportKey.toUpperCase().startsWith("USB")) {
                    try { Thread.sleep(800); } catch (Exception ignored) {}
                }

                try {
                    // ✅ CORRIGÉ (28 août 2026, demande Paul — "avant je
                    // n'avais pas de connected ready avant entre deux
                    // running_flowing") — sur un démarrage frais
                    // (freshStart=true), on SAIT avec certitude que l'état
                    // est CONNECTED (ARMED à l'instant, pas encore RUN) et
                    // qu'il n'y a pas de ticket pending — cette livraison
                    // vient d'être armée par CE MÊME appelant, quelques
                    // lignes plus haut, avec un preset fraîchement écrit.
                    // Les 2 lectures api_deliveryJobGet() ci-dessous (state
                    // puis ticketPending), chacune une vraie communication
                    // LCP séparée, ne servent qu'à distinguer ce cas d'une
                    // VRAIE reprise (où l'état est inconnu) — inutiles ici,
                    // et mesurées comme contribuant au délai de 5.7s
                    // observé entre ARMED et le vrai CMD_RUN. Sautées sur
                    // démarrage frais, direct vers CONTINUE. Le chemin de
                    // reprise après crash (freshStart=false, seul appelant
                    // restant à passer par cette branche) garde les
                    // vérifications complètes, inchangées.
                    String currentState = freshStart ? "CONNECTED" : "";
                    boolean tpFreshStart = false; // toujours faux sur un démarrage qu'on vient d'armer nous-même
                    if (!freshStart) {
                    try {
                        MultiRegisterApiFacadeImpl facadeCheck =
                            new MultiRegisterApiFacadeImpl(activity);
                        com.pa.lcr.lcp.ApiResult stateCheck =
                            facadeCheck.api_deliveryJobGet(jobId);
                        if (stateCheck != null && stateCheck.data != null)
                            currentState = stateCheck.data.optString("state", "");
                    } catch (Exception ignored) {}
                    }

                    if ("RUNNING_FLOWING".equals(currentState)
                            || "RUNNING_PAUSED".equals(currentState)) {
                        android.util.Log.i(TAG, "job/continue ignoré — déjà en " + currentState);
                        hasSeenFlowing = true;
                    } else if ("CONNECTED".equals(currentState)) {
                        // Vérifier si ticket pending — si oui, faire status B et laisser l'opérateur
                        boolean tp = tpFreshStart;
                        if (!freshStart) {
                        try {
                            MultiRegisterApiFacadeImpl facadeCheck2 =
                                new MultiRegisterApiFacadeImpl(activity);
                            com.pa.lcr.lcp.ApiResult stateCheck2 =
                                facadeCheck2.api_deliveryJobGet(jobId);
                            if (stateCheck2 != null && stateCheck2.data != null)
                                tp = stateCheck2.data.optInt("ticketPending", 0) == 1;
                        } catch (Exception ignored) {}
                        }

                        if (tp) {
                            android.util.Log.i(TAG, "Reprise: ticket pending — status B + attente opérateur");
                            try {
                                com.pa.lcr.lcp.DeliveryController dc =
                                    com.pa.lcr.lcp.RegisterSessionManager.get(activity)
                                        .getController(transportKey, node);
                                if (dc != null) {
                                    dc.requestStatus();
                                    Thread.sleep(200);
                                    dc.requestLiveSample();
                                }
                            } catch (Exception ignored) {}
                            android.util.Log.i(TAG, "pollJob: ticket pending — sortie poll, opérateur gère via bouton A");
                            // Sortir du poll — l'opérateur gère via bouton A
                            return;
                        } else {
                            // CONNECTED sans ticket pending — envoyer continue avec retry
                            boolean continueOk = false;
                            for (int retry = 0; retry < 5; retry++) {
                                if (retry > 0) {
                                    try { Thread.sleep(600 + retry * 400L); } catch (Exception ignored) {}
                                }
                                MultiRegisterApiFacadeImpl facadeCont =
                                    new MultiRegisterApiFacadeImpl(activity);
                                com.pa.lcr.lcp.ApiResult rc =
                                    facadeCont.api_deliveryContinue(jobId, node);
                                android.util.Log.i(TAG,
                                    "job/continue [" + (retry+1) + "/5]: code="
                                    + (rc != null ? rc.code : "null")
                                    + " msg=" + (rc != null ? rc.msg : "null"));
                                logEvent(serialId, woNum, DeliveryLogStore.LEVEL_INFO,
                                    "JOB_CONTINUE",
                                    "retry=" + retry + " code=" + (rc != null ? rc.code : "null") +
                                    " msg=" + (rc != null ? rc.msg : "null"), null);
                                if (rc != null && rc.code == 1) {
                                    continueOk = true;
                                    break;
                                }
                            }
                            // ✅ REMIS (18 sept 2026, demande Paul — "il
                            // faut avoir la bonne lecture avant le
                            // running flowing... corriger le ui et
                            // json") — le battement seul (RegisterTabFragment)
                            // ne suffisait pas : il ne fait que REFLÉTER un
                            // changement déjà survenu, jamais le PROVOQUER —
                            // sans lecture active ici, rien ne garantit que
                            // dernierSaleNoConnu bouge avant que le flux ne
                            // démarre visuellement. Relit maintenant
                            // activement, plusieurs fois si besoin, JUSTE
                            // après Continue — donc AVANT que RUNNING_FLOWING
                            // ne soit vraiment en cours, jamais pendant.
                            // S'arrête dès que deux lectures consécutives
                            // sont identiques (valeur stabilisée), pas
                            // seulement dès qu'elle diffère de l'armement —
                            // pour éviter de s'arrêter sur une valeur qui
                            // continuerait de bouger. Écrit BD + JSON ici;
                            // l'UI suit automatiquement via le battement
                            // existant (dernierSaleNoConnu, mis à jour par
                            // cette même lecture), en général en quelques
                            // secondes.
                            if (continueOk) {
                                try {
                                    // ✅ AJOUTÉ (25 sept 2026, demande Paul
                                    // — "il faut trouver d'où ça vient" —
                                    // diagnostic pur, avant le vrai appel,
                                    // pour comparer la clé cherchée aux
                                    // clés réellement enregistrées à ce
                                    // moment précis.
                                    try {
                                        String diagCompare = com.pa.lcr.lcp.RegisterSessionManager.get(activity)
                                            .debugCompareKey(transportKey, node);
                                        com.pa.lcr.lcp.log.LogBus.api(node, "[DIAG-CONTROLEUR] " + diagCompare);
                                    } catch (Exception ignoredDiag) {}
                                    com.pa.lcr.lcp.DeliveryController dcApresContinue =
                                        com.pa.lcr.lcp.RegisterSessionManager.get(activity)
                                            .getController(transportKey, node);
                                    // ✅ AJOUTÉ (23 sept 2026, demande Paul
                                    // — la trace "lecture avant
                                    // RUNNING_FLOWING" absente sur le
                                    // ticket 265/apr-5004515 sans aucune
                                    // erreur visible) — si dcApresContinue
                                    // est null ici (recherche de
                                    // contrôleur défaillante juste après
                                    // un Continue qui vient de réussir),
                                    // TOUT ce bloc — y compris le
                                    // déclencheur 1 — était sauté
                                    // silencieusement, impressionObligatoireApresContinue
                                    // restant à son défaut (true) même sur
                                    // un registre qui n'exige pas
                                    // d'impression. Trace explicite ici
                                    // pour confirmer ou infirmer cette
                                    // hypothèse au prochain test.
                                    if (dcApresContinue == null) {
                                        try { com.pa.lcr.lcp.log.LogBus.api(node, "[LIVRAISON] contrôleur introuvable juste après Continue — jobId="
                                            + jobId + " — déclencheur 1 sauté (impression traitée comme obligatoire par défaut)"); } catch (Exception ignoredTraceNullDc) {}
                                    }
                                    boolean impressionObligatoireApresContinue = true;
                                    if (dcApresContinue != null) {
                                        try { impressionObligatoireApresContinue = !dcApresContinue.api_isTicketRequiredNeverPrint(); } catch (Exception ignoredReq) {}
                                    }
                                    if (!impressionObligatoireApresContinue && dcApresContinue != null) {
                                        // ✅ CORRIGÉ (23 sept 2026, demande
                                        // Paul — confirmé par log réel
                                        // (ticket 263→264, apr-5004515) :
                                        // le registre ne fait avancer
                                        // sale_number qu'à la VRAIE FIN de
                                        // la livraison, jamais avant —
                                        // attendre après Continue
                                        // n'apporte donc rien, la boucle
                                        // de stabilisation de 10s
                                        // attendait pour rien puis
                                        // affichait quand même l'ancien
                                        // numéro. Remplacée par une seule
                                        // lecture propre, juste avant
                                        // RUNNING_FLOWING — capture la
                                        // meilleure valeur connue à ce
                                        // moment (pas forcément la
                                        // finale), avec une trace claire
                                        // dans Support/le tab.
                                        String ticketStabilise = "";
                                        try {
                                            dcApresContinue.forceRefreshTicketEtSaleNoPourJob(jobId);
                                            // ✅ AJOUTÉ (21 oct 2026, demande Paul — "le but est d'avoir le ticket_number
                                            // (sales_number) dans le JSON running_flowing, pour reconstruire la livraison
                                            // dans l'apk") — preuve base 358/359 : cette lecture unique a renvoyé #22=0 alors
                                            // que 360/361 ont lu le bon numéro. Au plus 3 tentatives, ~1 s d'écart, SEULEMENT
                                            // si la valeur est vide ou 0. Lecture réussie du premier coup : aucune lecture en
                                            // plus. Jamais de numéro inventé : si les 3 échouent, le JSON reste celui du jobId
                                            // et le vrai numéro est relu à la fin de la livraison.
                                            for (int tentLect = 1; tentLect <= 3; tentLect++) {
                                                String lectureUnique = dcApresContinue.api_readTicketNo23Frais();
                                                if (lectureUnique != null && !lectureUnique.trim().isEmpty() && !"0".equals(lectureUnique.trim())) {
                                                    ticketStabilise = lectureUnique;
                                                    if (tentLect > 1) {
                                                        try { com.pa.lcr.lcp.log.LogBus.api(node, "[LIVRAISON] lecture avant RUNNING_FLOWING — réussie à la tentative "
                                                            + tentLect + "/3 — jobId=" + jobId + " valeur=" + lectureUnique); } catch (Exception ignoredLbT) {}
                                                    }
                                                    break;
                                                }
                                                try { com.pa.lcr.lcp.log.LogBus.api(node, "[LIVRAISON] lecture avant RUNNING_FLOWING — tentative "
                                                    + tentLect + "/3 sans sale_number (valeur=\"" + (lectureUnique == null ? "null" : lectureUnique) + "\") — jobId=" + jobId); } catch (Exception ignoredLbT) {}
                                                if (tentLect < 3) { try { Thread.sleep(1000); } catch (Exception ignoredSl) {} }
                                            }
                                        } catch (Exception ignoredRefresh) {}
                                        try { com.pa.lcr.lcp.log.LogBus.api(node, "[LIVRAISON] lecture avant RUNNING_FLOWING — jobId="
                                            + jobId + " valeur=" + ticketStabilise
                                            + (ticketStabilise.equals(ticketNoAtStart) ? " (identique à l'armement)" : " (changée depuis l'armement)")); } catch (Exception ignoredTraceAvant) {}
                                        if (!ticketStabilise.isEmpty()) {
                                            android.util.Log.i(TAG, "job/continue: lecture avant running_flowing — "
                                                + ticketNoAtStart + "→" + ticketStabilise);
                                            lastKnownTicketNo.put(ticketCacheKey(serialId, woNum), ticketStabilise);
                                            final String fTicketStab = ticketStabilise;
                                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbStab =
                                                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(activity);
                                            try {
                                                android.content.ContentValues cvStab = new android.content.ContentValues();
                                                cvStab.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_JOB_ID, jobId);
                                                cvStab.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_WO_NUM, woNum);
                                                cvStab.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TICKET_NO, fTicketStab);
                                                cvStab.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SALE_NO, fTicketStab);
                                                // ✅ CORRIGÉ (21 oct 2026, demande Paul — ligne fantôme 386) — si aucune ligne n'existe
                                                // encore pour ce job, l'INSERT recevait le stop_type par défaut du schéma (LIVRAISON,
                                                // donc ligne « finale » vide poussée à Dataverse). Marqué RUNNING_FLOWING : jamais poussé
                                                // tant que la vraie fin n'a pas écrit les vraies valeurs, et l'ANNULATION peut le remplacer.
                                                cvStab.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_STOP_TYPE, "RUNNING_FLOWING");
                                                cvStab.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SERIAL_ID, serialId != null ? serialId : "");
                                                cvStab.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_LCRNODE, node);
                                                dbStab.upsertByJobId(cvStab);
                                            } finally {
                                                try { dbStab.close(); } catch (Exception ignored) {}
                                            }
                                            try {
                                                com.pa.lcr.lcp.storage.LocalDeliveryBackup.BackupMatch existantStab =
                                                    com.pa.lcr.lcp.storage.LocalDeliveryBackup.findLatestByTicketNo(
                                                        activity.getApplicationContext(), jobId);
                                                org.json.JSONObject payloadStab;
                                                if (existantStab != null && existantStab.json != null) {
                                                    payloadStab = existantStab.json;
                                                } else {
                                                    payloadStab = new org.json.JSONObject();
                                                    payloadStab.put("job_id", jobId);
                                                    payloadStab.put("wo_num", woNum != null ? woNum : "");
                                                    payloadStab.put("wo_id_guid", woIdGuid != null ? woIdGuid : "");
                                                    String[] guidsStab = guidsLivraison(jobId, woNum, null);
                                                    payloadStab.put("stopid", guidsStab[0]);
                                                    payloadStab.put("productid", guidsStab[1]);
                                                    payloadStab.put("serial_id", serialId != null ? serialId : "");
                                                    payloadStab.put("lcrnode", node);
                                                    payloadStab.put("btmac", mac != null ? mac : "");
                                                    payloadStab.put("type", com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_ORIGINAL);
                                                    payloadStab.put("net_l", 0);
                                                    payloadStab.put("gross_l", 0);
                                                    payloadStab.put("payload_complet", "{\"status\":\"RUNNING_FLOWING\",\"job_id\":\"" + jobId + "\"}");
                                                }
                                                payloadStab.put("ticket_no", fTicketStab);
                                                payloadStab.put("sale_no", fTicketStab);
                                                payloadStab.put("backup_ts", System.currentTimeMillis());
                                                payloadStab.put("sync_status", com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING);
                                                com.pa.lcr.lcp.storage.LocalDeliveryBackup.backupDeliveryAsync(
                                                    activity.getApplicationContext(), woNum, jobId, payloadStab);
                                            } catch (Exception ignoredJsonStab) {}
                                        }
                                    }
                                } catch (Exception eStabOuter) {
                                    android.util.Log.w(TAG, "job/continue: stabilisation sale_number ERR (non-bloquant): " + eStabOuter.getMessage());
                                }
                            }
                            if (!continueOk && registreDejaEnLivraisonApresEchec(jobId, "continueOk")) {
                            // Le registre est EN livraison (reprise après perte de liaison) : le message de perte appartient au tab.
                            // Ni toast, ni ouverture de Configure, ni ligne d'erreur CONTINUE_FAILED poussée à Dataverse.
                        } else if (!continueOk) {
                                android.util.Log.w(TAG, "job/continue: échec après 5 tentatives — chauffeur prend charge");

                                // ✅ Détecter changement de ticket (impression entre-temps)
                                String ticketNow = "";
                                try {
                                    MultiRegisterApiFacadeImpl facadeT2 =
                                        new MultiRegisterApiFacadeImpl(activity);
                                    com.pa.lcr.lcp.ApiResult snap2 = facadeT2.api_deliveryJobGet(jobId);
                                    if (snap2 != null && snap2.data != null)
                                        ticketNow = snap2.data.optString("ticket_no", "");
                                } catch (Exception ignored) {}
                                if (!ticketNow.isEmpty()) {
                                    lastKnownTicketNo.put(ticketCacheKey(serialId, woNum), ticketNow);
                                }

                                final boolean ticketChanged = !ticketNoAtStart.isEmpty()
                                    && !ticketNow.isEmpty()
                                    && !ticketNoAtStart.equals(ticketNow);
                                final String fTicketNow = ticketNow;

                                // ✅ Logger événement dans LcrDeliveryStatusDb + Dataverse
                                final String fWoNum2 = woNum;
                                final String fWoId2  = woIdGuid;
                                activity.runOnUiThread(() -> {
                                    activity.toast(ticketChanged
                                        ? "⚠️ Connexion perdue — ticket changé (" + ticketNoAtStart
                                            + "→" + fTicketNow + "). Reconnectez et relancez manuellement."
                                        : "⚠️ Registre non joignable — reconnectez via Configure et relancez manuellement.");
                                    activity.showPage(0);
                                });

                                // Logger dans SQLite + Dataverse
                                safeExecute(() -> {
                                    try {
                                        android.content.ContentValues cv =
                                            new android.content.ContentValues();
                                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_WO_NUM,    fWoNum2);
                                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_WO_ID_GUID, fWoId2);
                                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TICKET_NO, fTicketNow);
                                        // ✅ AJOUTÉ (26 août 2026, demande Paul
                                        // — même correctif que RegisterTabFragment,
                                        // trouvé via screenshot écran de cohérence)
                                        if (serialId != null && !serialId.trim().isEmpty()) {
                                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SERIAL_ID, serialId.trim());
                                        }
                                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_LCRNODE, node);
                                        // ✅ AJOUTÉ (27 août 2026, demande Paul —
                                        // "si on a l'adresse mac du BT on le veut aussi")
                                        if (mac != null && !mac.trim().isEmpty()) {
                                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_BTMAC, mac.trim());
                                        }
                                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TYPE,
                                            ticketChanged ? "TICKET_CHANGE" : "ERROR");
                                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_ERROR_CODE,
                                            "CONTINUE_FAILED");
                                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_ERROR_MSG,
                                            ticketChanged
                                                ? "Ticket changé pendant perte connexion: "
                                                    + ticketNoAtStart + "→" + fTicketNow
                                                : "job/continue échec après 5 tentatives");
                                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SOURCE,    "SYSTEM");
                                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_STOP_TYPE, "LIVRAISON");
                                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SYNC_STATUS,
                                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING);
                                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbTc1 =
                                            new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(activity);
                                        try {
                                            dbTc1.insertDelivery(cv);
                                        } finally {
                                            try { dbTc1.close(); } catch (Exception ignored) {}
                                        }
                                    } catch (Exception e) {
                                        // ✅ FIX (4 août 2026, demande Paul) — ce bloc enregistre déjà
                                        // une ERREUR (ticket changé / job-continue échoué). Si
                                        // l'enregistrement de l'erreur échoue lui-même, on se
                                        // retrouve avec une double invisibilité — ni l'erreur
                                        // d'origine ni cet échec ne laissent de trace. Exactement
                                        // la classe de bug du ticket 10909.
                                        com.pa.lcr.lcp.log.LogBus.err(
                                            node, "DeepLinkHandler.insertDelivery[TICKET_CHANGE/ERROR]", e);
                                    }
                                });

                                // ✅ Arrêter le poll — chauffeur prend charge
                                // ActiveDeliveryStore conserve woNum/woIdGuid/jobId pour reprise
                                logEvent(serialId, woNum, DeliveryLogStore.LEVEL_WARN,
                                    ticketChanged ? "TICKET_CHANGE" : "CONTINUE_FAILED",
                                    ticketChanged
                                        ? "Ticket " + ticketNoAtStart + "→" + fTicketNow
                                        : "job/continue échec après 5 tentatives", null);
                                return; // Sortir du poll
                            }
                        }
                    } else {
                        boolean continueOk2 = false;
                        for (int retry = 0; retry < 5; retry++) {
                            if (retry > 0) {
                                try { Thread.sleep(600 + retry * 400L); } catch (Exception ignored) {}
                            }
                            MultiRegisterApiFacadeImpl facadeCont =
                                new MultiRegisterApiFacadeImpl(activity);
                            com.pa.lcr.lcp.ApiResult rc =
                                facadeCont.api_deliveryContinue(jobId, node);
                            android.util.Log.i(TAG,
                                "job/continue [" + (retry+1) + "/5]: code="
                                + (rc != null ? rc.code : "null")
                                + " msg=" + (rc != null ? rc.msg : "null"));
                            logEvent(serialId, woNum, DeliveryLogStore.LEVEL_INFO,
                                "JOB_CONTINUE",
                                "retry=" + retry + " code=" + (rc != null ? rc.code : "null") +
                                " msg=" + (rc != null ? rc.msg : "null"), null);
                            if (rc != null && rc.code == 1) {
                                continueOk2 = true;
                                break;
                            }
                        }
                        if (!continueOk2 && registreDejaEnLivraisonApresEchec(jobId, "continueOk2")) {
                            // Le registre est EN livraison (reprise après perte de liaison) : le message de perte appartient au tab.
                            // Ni toast, ni ouverture de Configure, ni ligne d'erreur CONTINUE_FAILED poussée à Dataverse.
                        } else if (!continueOk2) {
                            android.util.Log.w(TAG, "job/continue: échec après 5 tentatives — chauffeur prend charge");

                            // ✅ Détecter changement de ticket
                            String ticketNow2 = "";
                            try {
                                MultiRegisterApiFacadeImpl facadeT3 =
                                    new MultiRegisterApiFacadeImpl(activity);
                                com.pa.lcr.lcp.ApiResult snap3 = facadeT3.api_deliveryJobGet(jobId);
                                if (snap3 != null && snap3.data != null)
                                    ticketNow2 = snap3.data.optString("ticket_no", "");
                            } catch (Exception ignored) {}
                            if (!ticketNow2.isEmpty()) {
                                lastKnownTicketNo.put(ticketCacheKey(serialId, woNum), ticketNow2);
                            }

                            final boolean ticketChanged2 = !ticketNoAtStart.isEmpty()
                                && !ticketNow2.isEmpty()
                                && !ticketNoAtStart.equals(ticketNow2);
                            final String fTicketNow2 = ticketNow2;
                            final String fWoNum3 = woNum;
                            final String fWoId3  = woIdGuid;

                            activity.runOnUiThread(() -> {
                                activity.toast(ticketChanged2
                                    ? "⚠️ Connexion perdue — ticket changé (" + ticketNoAtStart
                                        + "→" + fTicketNow2 + "). Reconnectez et relancez manuellement."
                                    : "⚠️ Registre non joignable — reconnectez via Configure et relancez manuellement.");
                                activity.showPage(0);
                            });

                            safeExecute(() -> {
                                try {
                                    android.content.ContentValues cv =
                                        new android.content.ContentValues();
                                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_WO_NUM,    fWoNum3);
                                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_WO_ID_GUID, fWoId3);
                                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TICKET_NO, fTicketNow2);
                                    // ✅ AJOUTÉ (26 août 2026, demande Paul —
                                    // même correctif que RegisterTabFragment)
                                    if (serialId != null && !serialId.trim().isEmpty()) {
                                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SERIAL_ID, serialId.trim());
                                    }
                                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_LCRNODE, node);
                                    // ✅ AJOUTÉ (27 août 2026, demande Paul —
                                    // "si on a l'adresse mac du BT on le veut aussi")
                                    if (mac != null && !mac.trim().isEmpty()) {
                                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_BTMAC, mac.trim());
                                    }
                                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TYPE,
                                        ticketChanged2 ? "TICKET_CHANGE" : "ERROR");
                                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_ERROR_CODE,
                                        "CONTINUE_FAILED");
                                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_ERROR_MSG,
                                        ticketChanged2
                                            ? "Ticket changé: " + ticketNoAtStart + "→" + fTicketNow2
                                            : "job/continue échec après 5 tentatives");
                                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SOURCE,    "SYSTEM");
                                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_STOP_TYPE, "LIVRAISON");
                                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SYNC_STATUS,
                                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING);
                                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbTc2 =
                                        new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(activity);
                                    try {
                                        dbTc2.insertDelivery(cv);
                                    } finally {
                                        try { dbTc2.close(); } catch (Exception ignored) {}
                                    }
                                } catch (Exception e) {
                                    // ✅ FIX (4 août 2026, demande Paul) — même cas que dbTc1 :
                                    // ce bloc enregistre déjà une ERREUR ; s'il échoue lui-même,
                                    // double invisibilité (ni l'erreur d'origine ni cet échec
                                    // ne laissent de trace).
                                    com.pa.lcr.lcp.log.LogBus.err(
                                        node, "DeepLinkHandler.insertDelivery[TICKET_CHANGE/ERROR#2]", e);
                                }
                            });

                            logEvent(serialId, woNum, DeliveryLogStore.LEVEL_WARN,
                                ticketChanged2 ? "TICKET_CHANGE" : "CONTINUE_FAILED",
                                ticketChanged2
                                    ? "Ticket " + ticketNoAtStart + "→" + fTicketNow2
                                    : "job/continue échec après 5 tentatives", null);
                            return; // Sortir du poll
                        }
                    }
                } catch (Exception e) {
                    android.util.Log.e(TAG, "job/continue ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.job", e); } catch (Exception ignored) {}
                    logError(serialId, woNum, "JOB_CONTINUE_ERROR", e.getMessage());
                }

                for (int i = 0; i < 600; i++) {
                    try { Thread.sleep(1000); } catch (Exception ignored) {}

                    // ✅ AJOUTÉ (25 sept 2026, demande Paul — investigation
                    // d'une vraie course confirmée par log réel : "terminée
                    // (preset atteint), validée" se déclenchait quand même
                    // pour un job venant d'être annulé par le chauffeur,
                    // poussé vers Dataverse en double par-dessus la vraie
                    // annulation — cette boucle, complètement séparée du
                    // Fragment, ne savait jamais qu'une annulation avait
                    // eu lieu). Arrête proprement le suivi dès que le
                    // drapeau partagé (ApiJob) confirme l'annulation — ne
                    // déclare jamais ce job "terminée avec succès" après
                    // ça, peu importe l'état du registre par la suite.
                    try {
                        com.pa.lcr.lcp.DeliveryController dcVerifCancel =
                            com.pa.lcr.lcp.RegisterSessionManager.get(activity).getController(transportKey, node);
                        if (dcVerifCancel != null && dcVerifCancel.isJobCancelledByOperator(jobId)) {
                            com.pa.lcr.lcp.log.LogBus.api(node, "[LIVRAISON] suivi arrêté — jobId="
                                + jobId + " annulé par le chauffeur, jamais déclaré terminé avec succès");
                            return;
                        }
                    } catch (Exception ignoredVerifCancel) {}

                    try {
                        MultiRegisterApiFacadeImpl facade =
                            new MultiRegisterApiFacadeImpl(activity);
                        com.pa.lcr.lcp.ApiResult r = facade.api_deliveryJobGet(jobId);
                        if (r == null) continue;

                        String state = null;
                        if (r.data != null)
                            state = r.data.optString("state", null);

                        // ✅ CORRIGÉ (28 août 2026, demande Paul — "est-ce
                        // que ces lignes sont nécessaires maintenant") —
                        // avant, loguait inconditionnellement à CHAQUE
                        // cycle de poll (~1s), répétant la même valeur
                        // pendant toute la durée d'un flow stable (jusqu'à
                        // 30+ lignes identiques pour une livraison de 30s).
                        // Ne log plus que sur un vrai changement — réutilise
                        // lastState, déjà déclaré plus haut pour STATE_CHANGE.
                        if (!java.util.Objects.equals(state, lastState)) {
                            android.util.Log.i(TAG, "pollJob: state=" + state);
                        }

                        // ✅ CORRIGÉ (22 sept 2026, demande Paul — Couche
                        // 1) — state=null pouvait être transitoire (une
                        // reconnexion, un tick manqué), pas forcément
                        // "job disparu pour de bon". N'abandonne
                        // maintenant qu'après 5 lectures null
                        // CONSÉCUTIVES (~5s, léger dans la fenêtre de
                        // 10 minutes) — remis à zéro dès qu'un vrai state
                        // revient. Visible dans Support dès la première
                        // fois, pas seulement à l'abandon final.
                        if (state == null || state.isEmpty()) {
                            consecutiveNullState++;
                            if (consecutiveNullState == 1) {
                                try { com.pa.lcr.lcp.log.LogBus.api(node, "[LIVRAISON] state=null — jobId="
                                    + jobId + " (1er, surveillance avant abandon)"); } catch (Exception ignoredTraceNull) {}
                            }
                            if (consecutiveNullState >= 5) {
                                android.util.Log.w(TAG, "pollJob: state=null 5x consécutives — job disparu, arrêt poll");
                                try { com.pa.lcr.lcp.log.LogBus.api(node, "[LIVRAISON] state=null persistant (5x) — jobId="
                                    + jobId + " — abandon du suivi"); } catch (Exception ignoredTraceNullAbandon) {}
                                return;
                            }
                            continue;
                        }
                        if (consecutiveNullState > 0) {
                            try { com.pa.lcr.lcp.log.LogBus.api(node, "[LIVRAISON] state revenu après "
                                + consecutiveNullState + " lecture(s) null — jobId=" + jobId); } catch (Exception ignoredTraceNullRecover) {}
                        }
                        consecutiveNullState = 0;

                        // ✅ AJOUTÉ (27 août 2026, demande Paul — "je veux
                        // avoir en bd chaque livraison qui a toi le
                        // ticket_number ou le sales_number") — cas exact du
                        // logcat fourni : logDeliveryEnd() re-clé déjà
                        // delivery_summary sous le vrai ticket_no (ex:
                        // "104") au moment du DONE, puis ce tick-ci passe en
                        // CONNECTED et appelle logEvent(serialId, woNum, ...)
                        // avec l'ancien woNum — ligne qui n'existe plus →
                        // FOREIGN KEY échoue, attemptId=-1. Rafraîchir le
                        // cache ici, à chaque tick, avant tout logEvent.
                        if (r.data != null) {
                            JSONObject resTick = r.data.optJSONObject("result");
                            String tNow = resTick != null ? resTick.optString("ticket_no", "") : "";
                            if (!tNow.isEmpty()) {
                                lastKnownTicketNo.put(ticketCacheKey(serialId, woNum), tNow);
                            }
                        }

                        if (state != null && !state.equals(lastState)) {
                            // ✅ CORRIGÉ (27 août 2026, demande Paul — "je ne
                            // suis pas censé avoir quoi que ce soit de
                            // requête SQL dans les fragments ou le
                            // running_flowing") — trouvé, confirmé par
                            // trace réelle : logEvent() (donc une vraie
                            // écriture SQLite) se déclenchait ici à chaque
                            // transition d'état, y compris l'entrée en
                            // RUNNING_FLOWING/RUNNING_PAUSED. state est déjà
                            // connu ici, pas besoin d'une lecture séparée du
                            // contrôleur — bloqué avant même de tenter
                            // l'écriture, pas juste rendu silencieux après.
                            boolean livraisonActivePourLog = "RUNNING_FLOWING".equals(state) || "RUNNING_PAUSED".equals(state);
                            if (!livraisonActivePourLog) {
                                logEvent(serialId, woNum, DeliveryLogStore.LEVEL_INFO,
                                    "STATE_CHANGE", "state=" + state, null);
                            }
                            // ✅ AJOUTÉ (22 sept 2026, demande Paul) — AVANT
                            // "lastState = state" juste en dessous, pour
                            // comparer contre la vraie valeur précédente,
                            // pas celle qu'on vient de lire. Réutilise
                            // "state"/"lastState", déjà suivis par la
                            // boucle — aucune lecture supplémentaire,
                            // jamais répété pendant que le flux continue
                            // (state==lastState ne rentre jamais dans ce
                            // bloc englobant).
                            if (("RUNNING_FLOWING".equals(state) || "RUNNING_PAUSED".equals(state)) && !hasSeenFlowing) {
                                try { com.pa.lcr.lcp.log.LogBus.api(node, "[LIVRAISON] RUNNING_FLOWING lancé — jobId=" + jobId); } catch (Exception ignoredTraceFlow) {}
                            }
                            if ("RUNNING_PAUSED".equals(state) && "RUNNING_FLOWING".equals(lastState)) {
                                try { com.pa.lcr.lcp.log.LogBus.api(node, "[LIVRAISON] pause détectée — jobId=" + jobId); } catch (Exception ignoredTracePause) {}
                            } else if ("RUNNING_FLOWING".equals(state) && "RUNNING_PAUSED".equals(lastState)) {
                                try { com.pa.lcr.lcp.log.LogBus.api(node, "[LIVRAISON] reprise après pause — jobId=" + jobId); } catch (Exception ignoredTraceResume) {}
                                // ✅ AJOUTÉ (24 sept 2026, demande Paul —
                                // "essaie de trouver l'erreur" — confirmé
                                // sur le ticket 284/apr-5004531 :
                                // delivery_uid/sale_no externes du fichier
                                // final restaient collés sur l'ancien
                                // ticket (283, celui d'avant la pause)
                                // même si le vrai "result" était correct.
                                // Trouvé : forceRefreshTicketEtSaleNoPourJob()
                                // n'est jamais appelée pour une reprise
                                // automatique (REPRISE-AUTO, ce soir) —
                                // seulement pour le clic Continuer normal.
                                // Reproduit ici le même appel, au même
                                // point de détection que la trace
                                // ci-dessus.
                                try {
                                    com.pa.lcr.lcp.DeliveryController dcReprise =
                                        com.pa.lcr.lcp.RegisterSessionManager.get(activity).getController(transportKey, node);
                                    if (dcReprise != null) dcReprise.forceRefreshTicketEtSaleNoPourJob(jobId);
                                } catch (Exception ignoredForceReprise) {}
                            }
                            lastState = state;
                        }

                        if ("RUNNING_FLOWING".equals(state) || "RUNNING_PAUSED".equals(state)) {
                            hasSeenFlowing = true;
                        }

                        // ✅ DONE ou TERMINATED
                        if ("DONE".equals(state) || "TERMINATED".equals(state)) {
                            if (deliveryDone[0]) return;
                            deliveryDone[0] = true;
                            if (!terminateSent) {
                                try {
                                    com.pa.lcr.lcp.DeliveryController dcRnd2 =
                                        com.pa.lcr.lcp.RegisterSessionManager.get(activity).getController(transportKey, node);
                                    if (traiterRunNonDemarre(dcRnd2, jobId, serialId, woNum, node)) return;
                                } catch (Exception ignoredRnd2) {}
                            }
                            try { com.pa.lcr.lcp.log.LogBus.api(node, "[ÉTAPE 4/5 FIN] livraison terminée (" + state + ") — jobId=" + jobId); } catch (Exception ignoredEt4b) {}
                            // ✅ AJOUTÉ (23 sept 2026, demande Paul —
                            // "déclencheur juste avant running_flowing et
                            // à la fin qui valide l'information") — force
                            // une relecture fraîche ici, à la vraie
                            // transition de fin, plutôt que de se fier au
                            // tick d'il y a jusqu'à 1s (la fréquence de
                            // cette boucle).
                            try {
                                com.pa.lcr.lcp.DeliveryController dcFinForce =
                                    com.pa.lcr.lcp.RegisterSessionManager.get(activity).getController(transportKey, node);
                                if (dcFinForce != null) {
                                    dcFinForce.forceRefreshTicketEtSaleNoPourJob(jobId);
                                    com.pa.lcr.lcp.ApiResult rFinForce =
                                        new MultiRegisterApiFacadeImpl(activity).api_deliveryJobGet(jobId);
                                    if (rFinForce != null && rFinForce.data != null) r = rFinForce;
                                }
                            } catch (Exception ignoredForceFin1) {}
                            String extraJson = (r.data != null) ? r.data.toString() : "{}";
                            android.util.Log.i(TAG, "Livraison DONE — " + extraJson);
                            try { com.pa.lcr.lcp.log.LogBus.api(node, "[LIVRAISON] terminée (DONE), validée — jobId=" + jobId); } catch (Exception ignoredTraceEnd1) {}
                            logDeliveryEnd(serialId, woNum, jobId, "DONE", extraJson, null);
                            onDeliveryEnded(woNum, woIdGuid, extraJson, node, serialId, mac);
                            return;
                        }

                        // ✅ PRINT_TIMEOUT: imprimante offline — écrire quand même dans Dataverse
                        if ("ERROR".equals(state) && r.data != null
                                && "PRINT_TIMEOUT".equals(r.data.optString("err", ""))) {
                            if (deliveryDone[0]) return;
                            deliveryDone[0] = true;
                            try {
                                com.pa.lcr.lcp.DeliveryController dcFinForce2 =
                                    com.pa.lcr.lcp.RegisterSessionManager.get(activity).getController(transportKey, node);
                                if (dcFinForce2 != null) {
                                    dcFinForce2.forceRefreshTicketEtSaleNoPourJob(jobId);
                                    com.pa.lcr.lcp.ApiResult rFinForce2 =
                                        new MultiRegisterApiFacadeImpl(activity).api_deliveryJobGet(jobId);
                                    if (rFinForce2 != null && rFinForce2.data != null) r = rFinForce2;
                                }
                            } catch (Exception ignoredForceFin2) {}
                            String extraJson = r.data != null ? r.data.toString() : "{}";
                            android.util.Log.w(TAG, "Livraison PRINT_TIMEOUT — Dataverse quand même — " + extraJson);
                            try { com.pa.lcr.lcp.log.LogBus.api(node, "[LIVRAISON] terminée (PRINT_TIMEOUT), validée — jobId=" + jobId); } catch (Exception ignoredTraceEnd2) {}
                            logDeliveryEnd(serialId, woNum, jobId, "DONE_PRINT_TIMEOUT", extraJson, null);
                            onDeliveryEnded(woNum, woIdGuid, extraJson, node, serialId, mac);
                            return;
                        }

                        // ✅ CONNECTED après terminate = fin propre
                        if ("CONNECTED".equals(state) && terminateSent) {
                            if (deliveryDone[0]) return;
                            deliveryDone[0] = true;
                            try {
                                com.pa.lcr.lcp.DeliveryController dcFinForce3 =
                                    com.pa.lcr.lcp.RegisterSessionManager.get(activity).getController(transportKey, node);
                                if (dcFinForce3 != null) {
                                    dcFinForce3.forceRefreshTicketEtSaleNoPourJob(jobId);
                                    com.pa.lcr.lcp.ApiResult rFinForce3 =
                                        new MultiRegisterApiFacadeImpl(activity).api_deliveryJobGet(jobId);
                                    if (rFinForce3 != null && rFinForce3.data != null) r = rFinForce3;
                                }
                            } catch (Exception ignoredForceFin3) {}
                            String extraJson = (r.data != null) ? r.data.toString() : "{}";
                            android.util.Log.i(TAG,
                                "Livraison terminée (CONNECTED post-terminate) — " + extraJson);
                            try { com.pa.lcr.lcp.log.LogBus.api(node, "[LIVRAISON] terminée (post-terminate), validée — jobId=" + jobId); } catch (Exception ignoredTraceEnd3) {}
                            logDeliveryEnd(serialId, woNum, jobId, "DONE", extraJson, null);
                            onDeliveryEnded(woNum, woIdGuid, extraJson, node, serialId, mac);
                            return;
                        }

                        // ✅ CONNECTED après FLOWING — le registre a terminé seul (preset atteint)
                        // Ne pas envoyer job/terminate — le registre a déjà imprimé.
                        // Terminer directement → retour Field Service.
                        if ("CONNECTED".equals(state) && hasSeenFlowing && !terminateSent) {
                            if (deliveryDone[0]) return;
                            deliveryDone[0] = true;
                            try {
                                com.pa.lcr.lcp.DeliveryController dcRnd =
                                    com.pa.lcr.lcp.RegisterSessionManager.get(activity).getController(transportKey, node);
                                if (traiterRunNonDemarre(dcRnd, jobId, serialId, woNum, node)) return;
                            } catch (Exception ignoredRnd) {}
                            try { com.pa.lcr.lcp.log.LogBus.api(node, "[ÉTAPE 4/5 FIN] le registre a terminé la livraison (preset atteint) — jobId=" + jobId); } catch (Exception ignoredEt4) {}
                            try {
                                com.pa.lcr.lcp.DeliveryController dcFinForce4 =
                                    com.pa.lcr.lcp.RegisterSessionManager.get(activity).getController(transportKey, node);
                                if (dcFinForce4 != null) {
                                    dcFinForce4.forceRefreshTicketEtSaleNoPourJob(jobId);
                                    com.pa.lcr.lcp.ApiResult rFinForce4 =
                                        new MultiRegisterApiFacadeImpl(activity).api_deliveryJobGet(jobId);
                                    if (rFinForce4 != null && rFinForce4.data != null) r = rFinForce4;
                                }
                            } catch (Exception ignoredForceFin4) {}
                            String extraJson = (r.data != null) ? r.data.toString() : "{}";
                            android.util.Log.i(TAG,
                                "Livraison terminée (CONNECTED preset atteint) — " + extraJson);
                            try { com.pa.lcr.lcp.log.LogBus.api(node, "[LIVRAISON] terminée (preset atteint), validée — jobId=" + jobId); } catch (Exception ignoredTraceEnd4) {}
                            logDeliveryEnd(serialId, woNum, jobId, "DONE", extraJson, null);
                            onDeliveryEnded(woNum, woIdGuid, extraJson, node, serialId, mac);
                            // ✅ AJOUTÉ (28 août 2026, demande Paul — "il
                            // faut vraiment récupérer l'état du registre
                            // pourquoi j'ai été obligé de faire status")
                            // — trouvé : ce même rafraîchissement immédiat
                            // (requestStatus()+requestLiveSample())
                            // existait déjà pour le cas "ticket pending"
                            // (voir plus haut dans cette même boucle),
                            // mais manquait ICI — laissant l'affichage
                            // figé sur l'ancien état (RUNNING_FLOWING)
                            // jusqu'à ce que Paul déclenche manuellement
                            // STATUS_B, 30 secondes plus tard dans le log
                            // fourni. Même patron, appliqué ici aussi.
                            try {
                                com.pa.lcr.lcp.DeliveryController dcFin =
                                    com.pa.lcr.lcp.RegisterSessionManager.get(activity)
                                        .getController(transportKey, node);
                                if (dcFin != null) {
                                    dcFin.requestStatus();
                                    Thread.sleep(200);
                                    dcFin.requestLiveSample();
                                }
                            } catch (Exception ignored) {}
                            return;
                        }

                        // ✅ RUNNING_PAUSED — NE PAS terminer automatiquement.
                        // L'opérateur doit cliquer "Terminer" dans le tab.
                        // Le terminate automatique causait une impression non voulue
                        // quand la venne était coupée manuellement avant le preset.

                    } catch (Exception ignored) {}
                }

                android.util.Log.w(TAG, "pollJob: timeout 10min sans DONE");
                logError(serialId, woNum, "POLL_TIMEOUT", "Timeout 10 minutes sans DONE");
                retournerFieldService(woNum, woIdGuid, "erreur_timeout",
                    buildErrorJson("POLL_TIMEOUT", "Timeout 10 minutes"));

            } catch (Exception e) {
                android.util.Log.e(TAG, "pollJob ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.pollJob", e); } catch (Exception ignored) {}
                logError(serialId, woNum, "POLL_EXCEPTION", e.getMessage());
                retournerFieldService(woNum, woIdGuid, "erreur",
                    buildErrorJson("POLL_EXCEPTION", e.getMessage()));
            } finally {
                // ✅ Toujours retirer du set — libère le guard pour ce jobId
                activePolls.remove(jobId);
            }
        });
        // ✅ AJOUTÉ (8 sept 2026, demande Paul — trouvé, confirmé avec
        // certitude par le code de safeExecute() : si btExec est déjà
        // fermé au moment exact de cet appel (Activity recréée/détruite
        // pendant l'appel), la tâche ci-dessus n'entre jamais dans son
        // try/finally — donc activePolls.remove(jobId) plus haut ne
        // s'exécute JAMAIS non plus, laissant ce jobId figé dans le Set
        // statique pour toujours. Confirmé responsable d'un vrai cas de
        // terrain : armement réussi (BD écrite, ActiveDeliveryStore=
        // STARTED), mais job/continue (CMD_RUN) jamais envoyé — le
        // registre restait à net=0 indéfiniment, sans aucune trace dans
        // Support (l'avertissement d'origine n'utilisait que
        // android.util.Log.w(), invisible dans Support). Nettoyage +
        // vraie visibilité ajoutés ici.
        if (!planifie) {
            activePolls.remove(jobId);
            com.pa.lcr.lcp.log.LogBus.err(node,
                "DeepLinkHandler.pollJobUntilDone.REJETE",
                new Exception("Tâche de poll rejetée (Activity recréée/détruite pendant l'appel) — "
                    + "jobId=" + jobId + " wo=" + woNum + " — armement réussi mais job/continue JAMAIS envoyé, "
                    + "livraison restera à net=0 tant qu'elle n'est pas relancée"));
        }
    }

    // =========================================================
    // Fin de livraison
    // =========================================================

    public void onDeliveryEnded(String woNum, String extraJson) {
        onDeliveryEnded(woNum, "", extraJson);
    }

    public void onDeliveryEnded(String woNum, String woIdGuid, String extraJson) {
        // ✅ CORRIGÉ (28 août 2026, demande Paul — "les vides ne sont pas
        // supposés l'être... le node, le #série") — cette surcharge (3-arg)
        // relayait vers currentNode/currentSerialId, des champs PARTAGÉS de
        // DeepLinkHandler, jamais mis à jour hors de handleDeepLink() — une
        // livraison arrivée par tout autre chemin (reconnexion, retry)
        // héritait de node=0/serialId="" au moment d'écrire dans
        // LcrDeliveryStatusDb, puis vers Dataverse. Conservée pour tout
        // appelant existant qui n'a pas node/serialId sous la main — mais
        // le VRAI point d'entrée est maintenant la surcharge 6-arg
        // ci-dessous, appelée directement par pollJobUntilDone() (qui, lui,
        // a déjà node/serialId/mac en paramètres explicites, jamais
        // partagés). Pas de champ partagé équivalent pour le mac — repli
        // sur chaîne vide plutôt que d'en inventer un nouveau.
        onDeliveryEnded(woNum, woIdGuid, extraJson, currentNode, currentSerialId, "");
    }

    // ✅ CORRIGÉ (à l'instant — build cassé, "no suitable method found") —
    // j'avais remplacé cette surcharge 5-arg par la 6-arg au lieu d'en
    // garder une EN PLUS de l'autre. MainActivity.onDeliveryEnded(5-arg)
    // appelle encore celle-ci — sans elle, ça ne compile pas. Relais
    // simple vers la 6-arg, mac="" (pas d'info mac disponible à ce
    // point d'appel précis).
    public void onDeliveryEnded(String woNum, String woIdGuid, String extraJson,
                                 int nodeParam, String serialIdParam) {
        onDeliveryEnded(woNum, woIdGuid, extraJson, nodeParam, serialIdParam, "");
    }

    // ✅ AJOUTÉ (28 août 2026, demande Paul — même correctif, "oublie pas
    // d'ajouter toujours le woguid, le bt mac") — vraie implémentation,
    // avec node/serialId/mac REÇUS EN PARAMÈTRES au lieu d'être lus
    // depuis un état partagé potentiellement périmé/jamais initialisé
    // pour ce chemin d'appel précis. woIdGuid était déjà correctement un
    // paramètre explicite depuis le début — seul mac manquait
    // complètement de l'insertion locale jusqu'ici (voir plus bas,
    // COL_BTMAC jamais posé).
    public void onDeliveryEnded(String woNum, String woIdGuid, String extraJson,
                                 int nodeParam, String serialIdParam, String macParam) {
        // ✅ AJOUTÉ (9 oct 2026, demande Paul) — stopid / productid de la livraison courante,
        // lus AVANT clear() (le store est vidé juste en dessous) — repli pour la ligne finale.
        final String[] guidsFinStore = guidsLivraison(null, woNum, null);
        // ✅ Effacer la livraison courante
        try { new ActiveDeliveryStore(activity).clear(); } catch (Exception ignored) {}
        android.util.Log.i(TAG,
            "Livraison terminée — WO=" + woNum + " extra=" + extraJson);

        // ✅ Écrire dans LcrDeliveryStatusDb (offline safe) avant retour FSM
        safeExecute(() -> {
            try {
                JSONObject d      = new JSONObject(extraJson != null ? extraJson : "{}");
                String extraJsonCorrige = extraJson;
                JSONObject result = d.optJSONObject("result");
                JSONObject tick   = d.optJSONObject("tick");

                double netL      = 0, grossL   = 0;
                double deltaNet  = 0, deltaGross = 0;
                String ticketNo  = "", saleNo = "";
                String startUtc  = "", endUtc = "";
                double durationS = 0;
                int    produitNo = 0;
                String presetStatus = "EXACT";
                // ✅ AJOUTÉ (28 août 2026, demande Paul — "pourquoi as-tu
                // manqué de rigueur depuis le début... tu es capable de
                // voir les fonctions, les entrées, les sorties") — trouvé
                // en cartographiant systématiquement : onDeliveryEnded()
                // (la vraie fin normale, la plus fréquente) n'avait
                // JAMAIS été refactorisée pour utiliser la fonction
                // partagée — elle construisait encore son propre JSON
                // séparément, sans jamais extraire description/code/type
                // du tout. Extrait maintenant via la fonction utilitaire
                // partagée, qui vérifie plusieurs variantes possibles.
                String produitDescriptionFin = "";
                String produitCodeFin = "";
                int produitTypeFin = -1;

                if (result != null) {
                    netL       = result.optDouble("fs_net_l",    0);
                    grossL     = result.optDouble("fs_gross_l",  0);
                    deltaNet   = result.optDouble("net_delta_l", 0);
                    deltaGross = result.optDouble("gross_delta_l", 0);
                    ticketNo   = result.optString("ticket_no",   "");
                    saleNo     = result.optString("sale_no",     "");
                    // ✅ AJOUTÉ (2 sept 2026, demande Paul — "est-ce qu'on
                    // est certain qu'on envoie le sales_number=ticket_number
                    // dans le wo de fieldservice et dans dataverse") —
                    // trouvé : ticketNo et saleNo étaient lus séparément
                    // ICI, sans jamais se repli l'un sur l'autre — la
                    // même règle déjà établie ailleurs (sale_number sert
                    // de ticket_number quand le registre n'exige jamais
                    // l'impression) n'était jamais appliquée dans ce
                    // chemin précis (fin de livraison normale). Sans ce
                    // repli, filgo_ticket_no (envoyé à Dataverse) restait
                    // vide même quand sale_no était parfaitement connu.
                    if (ticketNo.isEmpty() && !saleNo.isEmpty()) ticketNo = saleNo;
                    if (saleNo.isEmpty() && !ticketNo.isEmpty()) saleNo = ticketNo;
                    // ✅ AJOUTÉ (2 sept 2026, demande Paul — "il faut que
                    // tu te souviennes que des infos sont dans les
                    // payload aussi") — trouvé : mon correctif précédent
                    // ne touchait que les variables racine (ticketNo/
                    // saleNo), jamais le "result" NICHÉ à l'intérieur
                    // d'extraJsonCorrige lui-même — passé tel quel comme
                    // payloadExtra. payload_complet aurait donc gardé
                    // ticket_no/sale_no vides malgré la correction des
                    // champs racine. Injecte le même repli dans le
                    // result niché, puis reconstruit extraJsonCorrige (la
                    // chaîne réellement passée plus loin) depuis d
                    // modifié.
                    try {
                        result.put("ticket_no", ticketNo);
                        result.put("sale_no", saleNo);
                        extraJsonCorrige = d.toString();
                    } catch (Exception eNestedFix) {
                        android.util.Log.w(TAG, "Injection ticket_no/sale_no dans payload_complet ERR (non-bloquant): " + eNestedFix.getMessage());
                    }
                    startUtc   = result.optString("start_utc",   "");
                    endUtc     = result.optString("end_utc",     "");
                    durationS  = result.optDouble("duration_s",  0);
                    produitNo  = result.optInt("product_number", 0);
                }
                // ✅ AJOUTÉ (21 sept 2026, demande Paul — "je te confirme
                // que c'est ce qui arrive. on ne veut pas ça. et
                // personne n'a demandé de fonctionner autrement") —
                // trouvé : si "result" est absent d'extraJson à ce
                // moment précis (variable selon le chemin exact de
                // détection de fin parmi les 4 possibles), ticketNo
                // reste vide, et backupDelivery() retombe alors
                // silencieusement sur un nom de fichier horodaté au
                // lieu du vrai ticket — jamais demandé, jamais voulu.
                // Relit maintenant en direct sur le registre (même
                // mécanisme fiable établi toute la soirée) si ticketNo
                // est encore vide à ce stade — jamais de repli
                // horodaté silencieux.
                if (ticketNo.isEmpty()) {
                    try {
                        com.pa.lcr.lcp.DeliveryController dcFinVide =
                            com.pa.lcr.lcp.RegisterSessionManager.get(activity)
                                .getController(macParam, nodeParam);
                        if (dcFinVide != null) {
                            String ticketFinVide = dcFinVide.api_readTicketNo23Frais();
                            if (ticketFinVide != null && !ticketFinVide.trim().isEmpty()) {
                                ticketNo = ticketFinVide.trim();
                                saleNo = ticketNo;
                                android.util.Log.w(TAG, "onDeliveryEnded: ticket_no absent de \"result\" — relu en direct sur le registre: " + ticketNo);
                            }
                        }
                    } catch (Exception eTicketFinVide) {
                        android.util.Log.w(TAG, "onDeliveryEnded: relecture ticket_no (result absent) ERR (non-bloquant): " + eTicketFinVide.getMessage());
                    }
                }
                // ✅ AJOUTÉ (19 nov 2026, demande Paul — fichiers …_1795123375604 / …_1795123507302 : ticket_no vide à la racine alors que
                // le payload porte ticket_no/sale_no 456 / 457) — les registres « jamais d'impression » laissent le champ #23 à 0 : la
                // relecture ci-dessus ne rend rien, mais le numéro de vente (#22) = ticket_number est déjà dans le snapshot de fin.
                // Dernier repli, après la relecture du registre : ticket_no/sale_no/delivery_uid du snapshot, SEULEMENT si ce numéro
                // n'appartient pas déjà à une AUTRE livraison du même registre (snapshot périmé d'un cycle précédent = jamais utilisé).
                if (ticketNo.isEmpty()) {
                    try {
                        String tSnap = d.optString("ticket_no", "").trim();
                        if (tSnap.isEmpty()) tSnap = d.optString("sale_no", "").trim();
                        if (tSnap.isEmpty()) {
                            String uidSnap = d.optString("delivery_uid", "");
                            String pref = woNum != null ? woNum + "-" : "";
                            if (!pref.isEmpty() && uidSnap.startsWith(pref)) tSnap = uidSnap.substring(pref.length()).trim();
                        }
                        if (!tSnap.isEmpty() && !"0".equals(tSnap)) {
                            boolean prisParAutre = false;
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbTk =
                                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(activity);
                            try {
                                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow exTk =
                                    dbTk.getByTicketNoAndSerial(tSnap, serialIdParam != null ? serialIdParam : "");
                                String jobFin = d.optString("jobId", "");
                                prisParAutre = exTk != null && exTk.jobId != null && !exTk.jobId.isEmpty()
                                    && !exTk.jobId.equals(jobFin);
                            } finally {
                                try { dbTk.close(); } catch (Exception ignoredTk) {}
                            }
                            if (!prisParAutre) {
                                ticketNo = tSnap;
                                if (saleNo.isEmpty()) saleNo = tSnap;
                                android.util.Log.w(TAG, "onDeliveryEnded: ticket_no vide — repris du snapshot de fin (numéro de vente): " + ticketNo);
                                try { com.pa.lcr.lcp.log.LogBus.api(nodeParam, "[TICKET-SNAPSHOT] ticket_no absent de result et #23=0 — numéro de vente du snapshot utilisé: " + ticketNo); } catch (Exception ignoredLbTk) {}
                            }
                        }
                    } catch (Exception eTkSnap) {
                        android.util.Log.w(TAG, "onDeliveryEnded: repli ticket snapshot ERR (non-bloquant): " + eTkSnap.getMessage());
                    }
                }
                // ✅ CORRIGÉ (20 oct 2026, demande Paul — ticket 351 : fin par le bouton Terminer pendant la pause) :
                // FILET-TERMINER n'envoie ni produit ni preset (produitNo=0, preset_requested=0). Comme cette
                // fin passe par upsertByJobId(), la ligne de CETTE livraison (créée à 23:15:33Z avec son produit
                // et son preset) était mise à jour avec produit_no=0 / preset_l=0 / description vide : litres
                // justes, produit et preset perdus, puis poussés ainsi à Dataverse. Même principe que la garde
                // du ticket plus bas : une valeur déjà connue pour ce job_id n'est jamais remplacée par du vide.
                double presetExistantFin = 0;
                try {
                    String jobIdGardeProd = d.optString("jobId", "");
                    if (!jobIdGardeProd.isEmpty() && (produitNo <= 0 || d.optDouble("preset_requested", 0) <= 0)) {
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbGardeProd =
                            new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(activity);
                        try {
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow exGardeProd =
                                dbGardeProd.getByJobId(jobIdGardeProd);
                            if (exGardeProd != null) {
                                if (produitNo <= 0 && exGardeProd.produitNo > 0) {
                                    produitNo = exGardeProd.produitNo;
                                    android.util.Log.w(TAG, "onDeliveryEnded: produit absent de la fin — produit_no existant conservé=" + produitNo);
                                }
                                if (exGardeProd.presetL > 0) presetExistantFin = exGardeProd.presetL;
                            }
                        } finally {
                            try { dbGardeProd.close(); } catch (Exception ignoredGp) {}
                        }
                    }
                } catch (Exception eGardeProd) {
                    android.util.Log.w(TAG, "onDeliveryEnded: garde produit/preset ERR (non-bloquant): " + eGardeProd.getMessage());
                }
                if (produitNo > 0) {
                    try {
                        com.pa.lcr.lcp.storage.RegisterProductStore prodStoreFin =
                            new com.pa.lcr.lcp.storage.RegisterProductStore(activity);
                        java.util.List<com.pa.lcr.lcp.storage.RegisterProductStore.Row> lignesFin =
                            prodStoreFin.getAll(serialIdParam, nodeParam);
                        if (lignesFin.isEmpty()) lignesFin = prodStoreFin.getAll(serialIdParam);
                        for (com.pa.lcr.lcp.storage.RegisterProductStore.Row ligneFin : lignesFin) {
                            if (ligneFin.noteIdx == produitNo) {
                                produitDescriptionFin = ligneFin.description;
                                produitCodeFin = ligneFin.productCode;
                                produitTypeFin = ligneFin.productType;
                                break;
                            }
                        }
                    } catch (Exception e) {
                        android.util.Log.w(TAG, "Recherche produit (fin normale) ERR (non-bloquant): " + e.getMessage());
                    }
                }
                // Fallback tick
                if ((netL == 0 || grossL == 0) && tick != null) {
                    double tn = tick.optDouble("net", 0);
                    double tg = tick.optDouble("gross", 0);
                    if (tn > 0) netL   = tn;
                    if (tg > 0) grossL = tg;
                }

                // preset_status
                double presetL = d.optDouble("preset_requested", 0);
                if (presetL <= 0 && presetExistantFin > 0) {
                    presetL = presetExistantFin;
                    android.util.Log.w(TAG, "onDeliveryEnded: preset absent de la fin — preset_l existant conservé=" + presetL);
                }
                if (presetL > 0) {
                    if (Math.abs(netL - presetL) < 0.2)       presetStatus = "EXACT";
                    else if (netL < presetL)                   presetStatus = "UNDER";
                    else                                       presetStatus = "OVER";
                }

                // lcrnode + serialId depuis contexte livraison courante
                // ✅ CORRIGÉ (28 août 2026) — nodeParam/serialIdParam reçus
                // en paramètres (voir surcharge 5-arg ci-dessus), plus
                // jamais currentNode/currentSerialId (partagés, périmés
                // hors du chemin handleDeepLink()).
                int lcrnode = nodeParam;
                String serialId = serialIdParam;
                // ✅ AJOUTÉ (28 août 2026, demande Paul — "oublie pas
                // d'ajouter toujours le woguid, le bt mac") — COL_BTMAC
                // était complètement absent de cette insertion jusqu'ici,
                // contrairement à d'autres blocs du fichier (lignes ~1531,
                // ~1645) qui, eux, l'incluaient déjà. Corrigé pour
                // cohérence — toujours écrit ici aussi maintenant.
                String mac = macParam;

                // ✅ AJOUTÉ (9 oct 2026, demande Paul) — stopid / productid : d'abord la ligne
                // d'armement de CETTE livraison (même job_id), puis le store lu avant clear().
                String[] guidsFin = guidsLivraison(d.optString("jobId", ""), woNum, null);
                if (guidsFin[0].isEmpty()) guidsFin[0] = guidsFinStore[0];
                if (guidsFin[1].isEmpty()) guidsFin[1] = guidsFinStore[1];
                // ✅ AJOUTÉ (19 nov 2026, demande Paul) — le JSON de FIN garde l'imputabilité posée à l'armement
                // (produit forcé par le livreur, registre substitué…) : le fichier de départ est supprimé à la fin.
                String extraJsonFin = extraJsonCorrige;
                try {
                    JSONObject dFin = new JSONObject(extraJsonCorrige != null ? extraJsonCorrige : "{}");
                    reporterImputabiliteArmement(dFin, d.optString("jobId", ""));
                    extraJsonFin = dFin.toString();
                } catch (Exception eImpFin) {
                    android.util.Log.w(TAG, "Report imputabilité (fin) ERR (non-bloquant): " + eImpFin.getMessage());
                }
                android.content.ContentValues cv =
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.construireLivraisonComplete(
                        d.optString("jobId", ""), woNum, woIdGuid, ticketNo, saleNo,
                        netL, grossL, serialId, lcrnode, mac,
                        produitNo, produitDescriptionFin, produitCodeFin, produitTypeFin, presetL,
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_ORIGINAL,
                        "LIVRAISON",
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING,
                        extraJsonFin, guidsFin[0], guidsFin[1]);
                cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_WO_ID_GUID,
                    woIdGuid != null ? woIdGuid.replace("{","").replace("}","") : "");
                cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_DELTA_NET_L,  deltaNet);
                cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_DELTA_GROSS_L,deltaGross);
                cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_PRESET_STATUS,presetStatus);
                cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_START_UTC,    startUtc);
                cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_END_UTC,      endUtc);
                cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_DURATION_S,   durationS);
                cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SOURCE,       "REGISTRE");

                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb lcrDb =
                    new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(activity);
                long localId;
                try {
                    // ✅ CORRIGÉ (2 sept 2026, demande Paul — "je veux pas
                    // de doublon corrige moi ca") — trouvé : cette fin de
                    // livraison utilisait insertDelivery() (toujours une
                    // NOUVELLE ligne), jamais upsertByJobId() (comme
                    // l'armement et la récupération) — créant une ligne
                    // séparée pour le même job_id au lieu de mettre à
                    // jour celle déjà correctement établie plus tôt dans
                    // le cycle de cette même livraison.
                    // ✅ AJOUTÉ (2 sept 2026, demande Paul — "vérifie le
                    // point resté en suspens : écrasement par payload
                    // périmé") — trouvé (confirmé par fichier réel) :
                    // r.data peut contenir des champs internes non
                    // synchronisés entre eux (state="CONNECTED" vrai,
                    // mais ticket_no/sale_no encore périmés d'un cycle
                    // précédent) — avec upsertByJobId, cette incohérence
                    // écraserait maintenant une valeur déjà correcte
                    // (établie par l'armement/la récupération) au lieu
                    // de simplement créer un doublon inoffensif comme
                    // avant. Garde-fou : si la ligne existante a déjà un
                    // ticket_no valide et que le nouveau semble vide ou
                    // suspect, préserve l'ancien plutôt que de l'écraser.
                    String jobIdPourGuard = cv.getAsString(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_JOB_ID);
                    if (jobIdPourGuard != null && !jobIdPourGuard.isEmpty()) {
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow existingPourGuard =
                            lcrDb.getByJobId(jobIdPourGuard);
                        if (existingPourGuard != null
                                && existingPourGuard.ticketNo != null && !existingPourGuard.ticketNo.isEmpty()) {
                            String nouveauTicketPourGuard = cv.getAsString(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TICKET_NO);
                            if (nouveauTicketPourGuard == null || nouveauTicketPourGuard.isEmpty()) {
                                android.util.Log.w(TAG, "onDeliveryEnded: nouveau ticket_no vide, préservation de l'existant=" + existingPourGuard.ticketNo);
                                cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TICKET_NO, existingPourGuard.ticketNo);
                                cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SALE_NO, existingPourGuard.saleNo);
                            }
                        }
                    }
                    localId = lcrDb.upsertByJobId(cv);
                } finally {
                    try { lcrDb.close(); } catch (Exception ignored) {}
                }
                android.util.Log.i(TAG, "LcrDeliveryStatusDb: id=" + localId
                    + " wo=" + woNum + " net=" + netL + " gross=" + grossL
                    + " ticket=" + ticketNo + " duration=" + durationS);

                // ✅ AJOUTÉ (28 août 2026, demande Paul — "j'ai le json
                // uniquement si je fais le bouton bleu, pas à la fin de la
                // livraison") — trouvé : backupDeliveryAsync() n'existait
                // QUE dans retournerAuWorkOrder() (déclenché par le clic
                // sur le bouton bleu, RegisterTabFragment.java) — jamais
                // ici, dans la vraie fin de livraison. Sur une BD vierge
                // (réinstall) sans que le chauffeur n'ait cliqué ce
                // bouton, il n'y avait donc AUCUNE trace locale survivant
                // au réinstall. Même structure exacte que celle déjà
                // utilisée ailleurs — écrite maintenant à la fin de
                // CHAQUE livraison, peu importe si le bouton bleu est
                // cliqué ou non par la suite.
                try {
                    // ✅ RETABLI (28 août 2026, demande Paul — "non on
                    // garde une ligne par transaction... on ne change
                    // rien on ajoute le running_flowing") — revient à
                    // ticket_no comme clé du nom de fichier (comportement
                    // d'origine). insertDelivery() reste une VRAIE ligne
                    // finale distincte de celle créée à l'armement
                    // (running_flowing, via upsertByJobId ailleurs) — pas
                    // une mise à jour de cette dernière. job_id reste
                    // dans le payload pour référence/traçabilité, mais ne
                    // sert plus de clé de fichier ici.
                    org.json.JSONObject backupPayloadFin =
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.construireJsonLivraisonComplet(
                            d.optString("jobId", ""), woNum, woIdGuid, ticketNo, saleNo,
                            netL, grossL, serialId, lcrnode, mac,
                            produitNo, produitDescriptionFin, produitCodeFin, produitTypeFin, presetL,
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_ORIGINAL,
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING,
                            extraJsonFin, guidsFin[0], guidsFin[1]);
                    com.pa.lcr.lcp.storage.LocalDeliveryBackup.backupDeliveryAsync(
                        activity.getApplicationContext(), woNum, ticketNo, backupPayloadFin);
                    // ✅ AJOUTÉ (17 sept 2026, demande Paul) — le fichier
                    // final (nommé par le vrai ticket) vient d'être écrit :
                    // le fichier d'armement (nommé par jobId, plus haut
                    // dans le flux) devient redondant, on le supprime.
                    com.pa.lcr.lcp.storage.LocalDeliveryBackup.deleteArmementBackupAsync(
                        activity.getApplicationContext(), woNum, d.optString("jobId", ""));
                } catch (Exception e) {
                    android.util.Log.w(TAG, "Backup local (fin de livraison) ERR (non-bloquant): " + e.getMessage());
                }

                // ✅ RETIRÉ (28 août 2026, demande Paul — "le plus robuste,
                // patchSummaryConsolidated, se déclenche automatiquement à
                // la fin") — ce patchDataverse() simple est remplacé par
                // l'appel à patchSummaryConsolidated() plus loin (dans le
                // bloc syncAll ci-dessous), qui réutilise le même token
                // déjà acquis — plus robuste (fusion+ETag), pas de
                // deuxième mécanisme séparé.

                // ✅ AJOUTÉ (28 août 2026, demande Paul — "actuellement dans
                // dataverse je n'ai aucune des livraisons tests que j'ai
                // fait" / "utiliser le guid du ticket delivery-uid") —
                // trouvé : ce chemin de sync (LcrDeliveryStatusDb →
                // LcrDeliverySync.pushPending(), un vrai POST par
                // ticket/wo_num, JAMAIS besoin d'un GUID FieldService à
                // l'avance) écrit correctement sync_status=PENDING ici,
                // mais RIEN ne déclenchait syncAll() après une livraison —
                // seul le login MSAL au tout premier démarrage de l'app
                // le faisait. La livraison attendait donc jusqu'à 15
                // minutes (le cycle périodique WorkManager) avant de
                // seulement être TENTÉE. Déclenché ici, immédiatement
                // après l'écriture PENDING — même patron que
                // DeliverySyncScheduler.triggerNow() déjà utilisé côté
                // patchDataverse() pour l'autre file (celle-là exige un
                // GUID, gérée séparément, sans changement ici).
                try {
                    com.pa.lcrdemo.auth.MsalTokenProvider tp =
                        new com.pa.lcrdemo.auth.MsalTokenProvider(activity);
                    tp.init(new com.pa.lcrdemo.auth.MsalTokenProvider.InitCallback() {
                        @Override public void onReady() {
                            tp.acquireTokenSilentFromWorker(
                                new com.pa.lcrdemo.auth.MsalTokenProvider.TokenCallback() {
                                @Override public void onSuccess(String token) {
                                    new Thread(() -> {
                                        try {
                                            com.pa.lcrdemo.dataverse.LcrDeliverySync.syncAll(activity, token);
                                        } catch (Exception e) {
                                            android.util.Log.w(TAG, "syncAll post-livraison ERR: " + e.getMessage());
                                        }
                                        // ✅ AJOUTÉ (28 août 2026, demande
                                        // Paul — "le plus robuste,
                                        // patchSummaryConsolidated, se
                                        // déclenche automatiquement à la
                                        // fin, dans la seule condition que
                                        // cela ne brise rien") — même
                                        // requête/construction EXACTE que
                                        // celle déjà utilisée par le
                                        // bouton bleu (RegisterTabFragment
                                        // .retournerAuWorkOrder()) —
                                        // getAllForWo(), filtre net>0 ou
                                        // ANNULATION, GUID depuis la
                                        // première ligne qui en a un.
                                        // Réutilise le MÊME token déjà
                                        // acquis ci-dessus — pas de
                                        // deuxième authentification. Le
                                        // bouton bleu garde son propre
                                        // appel, inchangé — redevient un
                                        // filet de sécurité, jamais le
                                        // seul chemin.
                                        try {
                                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb lcrFinal =
                                                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(activity);
                                            java.util.List<com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow> allRows;
                                            try {
                                                allRows = lcrFinal.getAllForWo(woNum);
                                            } finally {
                                                try { lcrFinal.close(); } catch (Exception ignored) {}
                                            }
                                            org.json.JSONArray livraisons = new org.json.JSONArray();
                                            String patchGuid = "";
                                            for (com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow r : allRows) {
                                                if (r.woIdGuid != null && !r.woIdGuid.isEmpty() && patchGuid.isEmpty()) {
                                                    patchGuid = r.woIdGuid;
                                                }
                                                if (r.netL > 0 || "ANNULATION".equals(r.type)) {
                                                    org.json.JSONObject entry = new org.json.JSONObject();
                                                    entry.put("ticket_no", r.ticketNo != null ? r.ticketNo : "");
                                                    entry.put("net_l",     r.netL);
                                                    entry.put("gross_l",   r.grossL);
                                                    entry.put("type",      r.type != null ? r.type : "");
                                                    entry.put("end_utc",   r.endUtc != null ? r.endUtc : "");
                                                    livraisons.put(entry);
                                                }
                                            }
                                            if (livraisons.length() > 0 && !patchGuid.isEmpty()) {
                                                com.pa.lcrdemo.dataverse.WorkOrderUpdater.patchSummaryConsolidated(
                                                    token, patchGuid, woNum, livraisons);
                                                android.util.Log.i(TAG, "patchSummaryConsolidated post-livraison OK — "
                                                    + livraisons.length() + " livraison(s), wo=" + woNum);
                                            }
                                        } catch (Exception e) {
                                            android.util.Log.w(TAG, "patchSummaryConsolidated post-livraison ERR (probablement hors ligne) — "
                                                + "mise en file pour retry automatique: " + e.getMessage());
                                            // ✅ AJOUTÉ (2 sept 2026, demande Paul — "le path doit
                                            // fonctionner offline et online comme le bouton
                                            // blue") — trouvé : ce chemin normal (fin de
                                            // livraison automatique) ne faisait que loguer
                                            // l'échec, sans jamais mettre en file — contrairement
                                            // au bouton bleu qui, lui, avait déjà ce filet. Même
                                            // mécanisme exact ici : DeliveryResultQueueDb, marqué
                                            // "consolidated", retry via DeliverySyncWorker dès que
                                            // le réseau revient.
                                            try {
                                                org.json.JSONObject queuePayloadEnd = new org.json.JSONObject();
                                                queuePayloadEnd.put("consolidated", true);
                                                queuePayloadEnd.put("workOrderId", woIdGuid != null ? woIdGuid : "");
                                                queuePayloadEnd.put("woNum", woNum != null ? woNum : "");
                                                String queueUidEnd = (woNum != null ? woNum : "wo") + "-consolidated-"
                                                    + System.currentTimeMillis();
                                                queuePayloadEnd.put("deliveryUid", queueUidEnd);
                                                com.pa.lcrdemo.dataverse.DeliveryResultQueueDb queueDbEnd =
                                                    new com.pa.lcrdemo.dataverse.DeliveryResultQueueDb(activity);
                                                try {
                                                    queueDbEnd.upsertPending(queueUidEnd, queuePayloadEnd.toString());
                                                } finally {
                                                    try { queueDbEnd.close(); } catch (Exception ignored) {}
                                                }
                                                com.pa.lcrdemo.dataverse.DeliverySyncScheduler.triggerNow(activity);
                                                android.util.Log.i(TAG, "patchSummaryConsolidated post-livraison — mise en file OK, retry dès réseau dispo");
                                            } catch (Exception eQueueEnd) {
                                                android.util.Log.w(TAG, "patchSummaryConsolidated post-livraison — mise en file ERR: " + eQueueEnd.getMessage());
                                            }
                                        }
                                    }).start();
                                }
                                @Override public void onError(Exception e) {
                                    android.util.Log.w(TAG, "syncAll post-livraison — token ERR: " + e.getMessage());
                                }
                            });
                        }
                        @Override public void onError(Exception e) {
                            android.util.Log.w(TAG, "syncAll post-livraison — MSAL init ERR: " + e.getMessage());
                        }
                    });
                } catch (Exception e) {
                    android.util.Log.w(TAG, "syncAll post-livraison — déclenchement ERR: " + e.getMessage());
                }

                // ✅ mettreAJourFieldService APRÈS l'insert — garantit que getAllForWo()
                // voit la livraison courante dans le payload consolidé
                mettreAJourFieldService(woNum, woIdGuid, "termine", extraJsonCorrige);
                marquerLivraisonTerminee(woNum);

            } catch (Exception e) {
                android.util.Log.e(TAG, "LcrDeliveryStatusDb ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.LcrDeliveryStatusDb", e); } catch (Exception ignored) {}
            }
        });
    }

    // =========================================================
    // Dernier résultat
    // =========================================================

    public static volatile String lastResultJson  = null;
    public static volatile String lastResultWoNum  = null;
    public static volatile String lastResultWoGuid = null;
    public static volatile long   lastResultTs     = 0;

    // =========================================================
    // Retour Field Service
    // =========================================================

    // ✅ AJOUTÉ (2 sept 2026, demande Paul — "j'arrive de deeplink. tout
    // le processus a été hijacké") — trouvé la vraie source : le
    // raccourci du bouton bleu (RegisterTabFragment, cas "déjà SYNCED")
    // appelait finish() SANS JAMAIS informer FieldService du résultat
    // (aucun appel à retournerFieldService(), donc lastResultJson/
    // LcrHttpService jamais mis à jour). FieldService, ne recevant
    // jamais de confirmation, a renvoyé le même deep link — hijackant
    // tout le processus suivant. Expose publiquement pour que le
    // raccourci puisse enfin informer FieldService avant de fermer.
    public void retournerFieldServicePublic(String woNum, String woIdGuid,
                                             String status, String extraJson) {
        retournerFieldService(woNum, woIdGuid, status, extraJson);
    }

    // ✅ AJOUTÉ (4 sept 2026, demande Paul — "tu as dérogé du processus de
    // livraison... ne pas démarrer de livraison car la on sait qu'il est
    // en running_flowing") — trouvé, confirmé par log réel : la
    // finalisation orpheline finalisait immédiatement sur un simple
    // CONNECTED, sans tenir compte du fait que le registre peut reprendre
    // RUNNING_FLOWING juste après (même livraison physique continue, pas
    // vraiment terminée — cycle continue/protocole déjà documenté
    // ailleurs). Exposé publiquement pour que la finalisation orpheline
    // reprenne le VRAI suivi (déjà conçu pour ce cas précis — "chemin de
    // reprise après crash") au lieu de finaliser prématurément sur un
    // état transitoire.
    public void pollJobUntilDonePublic(String jobId, int node, String woNum,
                                        String woIdGuid, String serialId, String mac) {
        pollJobUntilDone(jobId, node, woNum, woIdGuid, serialId, mac);
    }

    // ✅ AJOUTÉ (14 oct 2026, demande Paul — "il faut vraiment que le produit
    // soit validé avant l'armement") — PORTE UNIQUE, partagée par le chemin
    // normal (lancerLivraison) et le repli (connectBtByMacAndOpenTab). Le log
    // du 14 oct 11:10 montrait le repli armant à 11:10:44.759, AVANT
    // [INIT 1/7] (11:10:45.4) et [INIT 2/7] PRODUIT (11:10:51.3) : il n'avait
    // aucune porte. Sort dès que l'init est approuvée pour CE deep link
    // (RegisterTabFragment.isPeutDemarrerLivraison()) ; 30 s maximum.
    private boolean attendreInitApprouvee(RegisterTabFragment tab) {
        if (tab == null) return false;
        for (int waitProduit = 0; waitProduit < 300; waitProduit++) {
            if (tab.isPeutDemarrerLivraison()) return true;
            try { Thread.sleep(100); } catch (Exception ignored) {}
        }
        return false;
    }

    /** true = livraison annulée pour produit introuvable (dialogue affiché, le
     *  chauffeur reste dans le tab) ; l'appelant doit alors NE PAS armer. */
    private static int node0(RegisterTabFragment t) { try { return t.getNodeFromArgs(); } catch (Exception e) { return 0; } }

    private boolean produitMismatchBloque(RegisterTabFragment tabArmRef, String serialId, String woNum) {
        if (tabArmRef == null) return false;

                String raisonMismatch = tabArmRef.getProduitDeepLinkIntrouvableRaison();
                // ✅ AJOUTÉ (17 nov 2026, demande Paul) — pas d'armement tant que le produit du registre ne concorde pas
                // avec le deeplink, sauf choix express du chauffeur (appui long + mot de passe sur l'écran simplifié).
                if (raisonMismatch == null || raisonMismatch.isEmpty()) {
                    String raisonNonConcord = tabArmRef.raisonProduitNonConcordant(woNum);
                    if (raisonNonConcord != null) raisonMismatch = raisonNonConcord + " — appui long sur l’encadré vert du produit pour le changer (mot de passe), ou retour au bon de travail.";
                }
                if (raisonMismatch != null && !raisonMismatch.isEmpty()) {
                    android.util.Log.w(TAG, "lancerLivraison: REFUS armement — mismatch produit: " + raisonMismatch);
                    logError(serialId, woNum, "PRODUIT_MISMATCH", raisonMismatch);
                    // ✅ CORRIGÉ (14 sept 2026, demande Paul — bug trouvé
                    // via diff complet, confirmé par un vrai enregistrement
                    // Dataverse qui marchait à 14:18 et plus après) —
                    // retournerFieldService() était le SEUL endroit qui
                    // nettoie le verrou ActiveDeliveryStore (PENDING). En
                    // le retirant plus bas sans le remplacer, ce verrou ne
                    // se nettoyait plus JAMAIS ici — bloquant tout deep
                    // link suivant, même pour un WO complètement
                    // différent. Nettoyé directement, sans réintroduire
                    // retournerFieldService()/finish().
                    // ✅ REMPLACÉ (17 nov 2026, demande Paul) — on RESTE DANS LA BOUCLE : la demande du deeplink doit être complétée.
                    // Sortie 1 : le chauffeur choisit un produit après mot de passe (appui long sur l'encadré vert) → on arme,
                    //            et il devient imputable (voir buildArmementPayloadExtra).
                    // Sortie 2 : il annule la livraison → on n'arme pas ; le bouton bleu « Retour au bon de travail » apparaît.
                    final long debutAttenteMs = System.currentTimeMillis();
                    com.pa.lcr.lcp.log.LogBus.api(node0(tabArmRef), "[PRODUIT-BOUCLE] en attente d'un choix du chauffeur (mot de passe) ou d'une annulation — " + raisonMismatch);
                    activity.runOnUiThread(() -> {
                        try { android.widget.Toast.makeText(activity,
                                "Produit non concordant — appui long sur l’encadré vert (mot de passe) ou annulez", android.widget.Toast.LENGTH_LONG).show();
                        } catch (Exception ignoredToast) {}
                    });
                    final long delaiMaxMs = 30L * 60L * 1000L; // garde-fou : pas de fil bloqué indéfiniment
                    tabArmRef.attenteProduitChauffeur = true; // l'écran simplifié alerte (flamme + toc-toc)
                    try {
                    while (System.currentTimeMillis() - debutAttenteMs < delaiMaxMs) {
                        try { Thread.sleep(400); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                        if (!tabArmRef.isAdded()) break;
                        if (abandonBoucleProduitMs > debutAttenteMs) {
                            com.pa.lcr.lcp.log.LogBus.api(node0(tabArmRef), "[PRODUIT-BOUCLE] abandon — le chauffeur a choisi un autre registre");
                            try { new ActiveDeliveryStore(activity).clear(); } catch (Exception ignoredClearAb) {}
                            return true;
                        }
                        if (tabArmRef.derniereAnnulationOperateurMs() > debutAttenteMs) {
                            com.pa.lcr.lcp.log.LogBus.api(node0(tabArmRef), "[PRODUIT-BOUCLE] livraison annulée par le chauffeur — pas d'armement");
                            try { new ActiveDeliveryStore(activity).clear(); } catch (Exception ignoredClearProduit) {}
                            return true;
                        }
                        String encore = tabArmRef.getProduitDeepLinkIntrouvableRaison();
                        if ((encore == null || encore.isEmpty()) && tabArmRef.raisonProduitNonConcordant(woNum) == null) {
                            com.pa.lcr.lcp.log.LogBus.api(node0(tabArmRef), "[PRODUIT-BOUCLE] produit choisi par le chauffeur — poursuite de l'armement ("
                                + tabArmRef.getProduitChoisiParChauffeur() + ")");
                            return false;
                        }
                    }
                    } finally { tabArmRef.attenteProduitChauffeur = false; }
                    try { new ActiveDeliveryStore(activity).clear(); } catch (Exception ignoredClearProduit2) {}
                    return true;
                }
        return false;
    }

    /** Porte d'armement du REPLI : retrouve le tab, attend l'init approuvée,
     *  applique le contrôle de mismatch. Retourne le tab si on peut armer, null
     *  si refus (déjà géré : retour FS ou dialogue). */
    private RegisterTabFragment porteArmementRepli(String transportKey, int node, String serialId,
                                                    String woNum, String woIdGuid) {
        RegisterTabFragment tab = null;
        try {
            String mediaShort = activity.mediaShortFromTransportKey(transportKey);
            String tabKey = activity.tabKeyOf(mediaShort, node, serialId);
            for (int i = 0; i < 20 && tab == null; i++) {
                Fragment f = activity.getSupportFragmentManager().findFragmentByTag("regtab_" + tabKey);
                if (f instanceof RegisterTabFragment) { tab = (RegisterTabFragment) f; break; }
                try { Thread.sleep(500); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        if (!attendreInitApprouvee(tab)) {
            android.util.Log.w(TAG, "connectBtByMacAndOpenTab: REFUS armement — initialisation (7 étapes) jamais approuvée après 30s");
            logError(serialId, woNum, "INIT_NON_APPROUVEE", "Initialisation jamais complétée avant armement (registre/produit/preset/live/retour_wo) — livraison refusée par sécurité | "
                + (tab != null ? tab.diagnosticPorteArmement() : "[ARMEMENT-PORTE] onglet introuvable"));
            retournerFieldService(woNum, woIdGuid, "erreur_init_non_approuvee",
                buildErrorJson("INIT_NON_APPROUVEE", "L'initialisation n'a pas pu se compléter avant l'armement — livraison refusée par sécurité. Réessayez, ou vérifiez le registre."));
            return null;
        }
        if (produitMismatchBloque(tab, serialId, woNum)) return null;
        return tab;
    }


    // ✅ AJOUTÉ (21 déc 2026, demande Paul — « je veux être capable de faire une nouvelle livraison sans imprimante ») — export Support
    // 13:49–13:57 : imprimante éteinte, le registre (mode ticket #37 = 1) reste en END_DELIVERY et répond « occupé » (0x26) à ~92 % des
    // requêtes, par petites rafales de réponses normales environ toutes les 30 s. Les anciens 3 essais espacés de 300 ms (≈ 1 s) tombaient
    // entre deux rafales : armement refusé (erreur_sale_number_indisponible) et retour à Field Service. Les écritures et commandes
    // (délai 30 s) passaient déjà ; seule cette pré-lecture était trop courte. Attend maintenant jusqu'à 40 s une lecture valide.
    private static final long ATTENTE_SALE_NUMBER_MAX_MS = 40_000L;

    private String lireSaleNumberAvecAttente(com.pa.lcr.lcp.DeliveryController c, int nodeLog, String origine) {
        if (c == null) return null;
        final long debut = System.currentTimeMillis();
        long dernierLog = 0L;
        String saleRaw = null;
        while (true) {
            try { saleRaw = c.api_readSaleNumberRaw(); } catch (Exception ignoredSale) { saleRaw = null; }
            if (saleRaw != null && !saleRaw.trim().isEmpty() && !"0".equals(saleRaw.trim())) {
                long att = System.currentTimeMillis() - debut;
                if (att > 2000L) {
                    try { com.pa.lcr.lcp.log.LogBus.api(nodeLog, "[ARMEMENT] sale_number lu après " + (att / 1000) + " s d'attente (registre occupé) — armement poursuivi (" + origine + ")"); } catch (Throwable ignoredLb) {}
                }
                return saleRaw;
            }
            long ecoule = System.currentTimeMillis() - debut;
            if (ecoule >= ATTENTE_SALE_NUMBER_MAX_MS) break;
            if (ecoule - dernierLog >= 10_000L) {
                dernierLog = ecoule;
                try { com.pa.lcr.lcp.log.LogBus.api(nodeLog, "[ARMEMENT] registre occupé (rc=0x26) — attente du sale_number avant d'armer (" + (ecoule / 1000)
                    + " s / " + (ATTENTE_SALE_NUMBER_MAX_MS / 1000) + " s) — " + origine); } catch (Throwable ignoredLb) {}
            }
            try { Thread.sleep(500); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
        }
        return saleRaw;
    }

    private void retournerFieldService(String woNum, String woIdGuid,
                                        String status, String extraJson) {
        // ✅ AJOUTÉ (8 sept 2026, demande Paul — "on respecte la solution
        // de chacun des erreurs possible, chacune de ses erreurs a une
        // résolution vrai") — trouvé : les 19 chemins d'erreur de
        // lancerLivraison()/handleDeepLink() passent TOUS par cette même
        // méthode (status="erreur_..."), mais aucun ne nettoyait jamais
        // ActiveDeliveryStore (écrit en PENDING dès la réception du deep
        // link) — le laissant figé pour toujours, bloquant tout deep link
        // suivant, même pour un WO différent. logError() (appelé juste
        // avant, à chaque site d'erreur) écrit déjà l'erreur dans Support
        // — c'était déjà visible. Ce qui manquait : une vraie clôture.
        // Chaque retour d'erreur EST la résolution de son propre
        // problème — donc chaque retour d'erreur nettoie maintenant le
        // verrou ici même, au seul endroit où les 19 convergent déjà —
        // pas une estimation d'âge, une vraie fermeture par erreur.
        // ❌ CORRIGÉ (8 sept 2026, même session, demande Paul — "le
        // livreur continue sa livraison normale, on laisse le processus
        // continuer") — trouvé un vrai défaut de ce correctif : ces 3
        // statuts précis signifient qu'UNE AUTRE livraison est
        // légitimement active/en attente — le nettoyer ici effacerait le
        // verrou d'une livraison qui continue réellement de couler,
        // exactement l'inverse de l'intention. Exclus explicitement.
        boolean autreLivraisonLegitimementActive =
            "erreur_livraison_en_cours".equals(status)
            || "erreur_livraison_pending_en_attente".equals(status)
            || "erreur_armement_en_cours".equals(status);
        if (status != null && status.startsWith("erreur") && !autreLivraisonLegitimementActive) {
            try {
                new com.pa.lcr.lcp.storage.ActiveDeliveryStore(activity).clear();
                com.pa.lcr.lcp.log.LogBus.api(0, "[ARMEMENT] PENDING nettoyé après erreur (" + status + ") wo=" + woNum);
            } catch (Exception eClearErr) {
                android.util.Log.w(TAG, "retournerFieldService: nettoyage PENDING ERR (non-bloquant): " + eClearErr.getMessage());
            }
        }
        try {
            String net    = "";
            String gross  = "";
            String ticket = "";
            try {
                JSONObject d = new JSONObject(extraJson != null ? extraJson : "{}");
                JSONObject result = d.optJSONObject("result");
                if (result != null) {
                    net    = String.valueOf(result.optDouble("fs_net_l",   0));
                    gross  = String.valueOf(result.optDouble("fs_gross_l", 0));
                    ticket = result.optString("ticket_no", "");
                    // ✅ AJOUTÉ (2 sept 2026, demande Paul) — repli sur
                    // sale_no si ticket_no vide (même règle que partout
                    // ailleurs) — jamais appliqué dans ce chemin précis
                    // (le vrai retour vers FieldService/Dataverse).
                    if (ticket.isEmpty()) ticket = result.optString("sale_no", "");
                    // ✅ AJOUTÉ (2 sept 2026, demande Paul — "des infos sont
                    // dans les payload aussi") — même repli injecté dans le
                    // result niché, extraJson reconstruit avant d'être
                    // réutilisé comme "payload" plus loin.
                    try {
                        result.put("ticket_no", ticket);
                        result.put("sale_no", ticket);
                        extraJson = d.toString();
                    } catch (Exception eNestedFixA) {
                        android.util.Log.w(TAG, "Injection ticket dans payload (retournerFieldService A) ERR (non-bloquant): " + eNestedFixA.getMessage());
                    }

                    // ✅ FIX universel: si stale ou valeurs nulles, utiliser le tick.
                    boolean stale  = d.optBoolean("stale", false);
                    double fsNet   = result.optDouble("fs_net_l",   0);
                    double fsGross = result.optDouble("fs_gross_l", 0);
                    if (stale || fsNet == 0 || fsGross == 0) {
                        JSONObject tick = d.optJSONObject("tick");
                        if (tick != null) {
                            double tickNet   = tick.optDouble("net",   0);
                            double tickGross = tick.optDouble("gross", 0);
                            if (tickNet > 0 && tickGross > 0) {
                                net   = String.valueOf(tickNet);
                                gross = String.valueOf(tickGross);
                                android.util.Log.i(TAG,
                                    "retournerFS: stale/zero corrigé — tick net=" + tickNet
                                    + " gross=" + tickGross);
                            }
                        }
                    }
                } else {
                    net   = String.valueOf(d.optDouble("net",   0));
                    gross = String.valueOf(d.optDouble("gross", 0));
                }
            } catch (Exception ignored) {}

            String woGuid = (woIdGuid != null && !woIdGuid.isEmpty()) ? woIdGuid : "";
            woGuid = woGuid.replace("{", "").replace("}", "");

            try {
                JSONObject lastResult = new JSONObject();
                lastResult.put("wonum",  woNum  != null ? woNum  : "");
                lastResult.put("woid",   woGuid);
                lastResult.put("net",    net);
                lastResult.put("gross",  gross);
                lastResult.put("ticket", ticket);
                lastResult.put("status", status != null ? status : "ok");
                lastResult.put("ts",     System.currentTimeMillis());
                if (extraJson != null) {
                    try { lastResult.put("payload", new JSONObject(extraJson)); }
                    catch (Exception ignored) {}
                }
                lastResultJson   = lastResult.toString();
                lastResultWoNum  = woNum;
                lastResultWoGuid = woGuid;
                lastResultTs     = System.currentTimeMillis();
                com.pa.lcrdemo.LcrHttpService.lastResultJson = lastResult.toString();
                android.util.Log.i(TAG, "last-result sauvegardé: wonum=" + woNum
                    + " net=" + net + " gross=" + gross + " ticket=" + ticket);

                final String fNetP   = net;
                final String fGrossP = gross;
                final String fTicketP = ticket;
                final String fGuidP  = woGuid;
                final String fWoNumP = woNum;
                final String fStatusP = status;
                patchDataverse(fGuidP, fWoNumP, fNetP, fGrossP, fTicketP, fStatusP);

            } catch (Exception e) {
                // ✅ FIX (4 août 2026, demande Paul) — patchDataverse() enqueue le
                // résultat de livraison pour sync Dataverse (DeliveryResultQueueDb).
                // Si ça échoue ici, la livraison ne sera JAMAIS mise en file —
                // aucun retry possible puisque rien n'a été enregistré. Risque
                // direct de perte de livraison, classe de bug ticket 10909.
                com.pa.lcr.lcp.log.LogBus.err(-1, "DeepLinkHandler.patchDataverse[retournerFS]", e);
            }

            final String fNet    = net;
            final String fGross  = gross;
            final String fTicket = ticket;
            final String fWoGuid = woGuid;
            final String fWoNum2 = woNum;
            final String fStatus = status;

            activity.runOnUiThread(() -> {
                try {
                    JSONObject lsData = new JSONObject();
                    try {
                        lsData.put("wonum",  fWoNum2 != null ? fWoNum2 : "");
                        lsData.put("woid",   fWoGuid);
                        lsData.put("net",    fNet);
                        lsData.put("gross",  fGross);
                        lsData.put("ticket", fTicket);
                        lsData.put("status", fStatus != null ? fStatus : "ok");
                        lsData.put("ts",     System.currentTimeMillis());
                    } catch (Exception ignored) {}

                    String js = "try { localStorage.setItem('lcr_last_result', '"
                        + lsData.toString().replace("'", "\\'") + "'); } catch(e) {}";

                    android.webkit.WebView wv = activity.getFieldServiceWebView();
                    if (wv != null) {
                        wv.evaluateJavascript(js, null);
                        android.util.Log.i(TAG, "localStorage écrit: " + lsData.toString());
                    } else {
                        android.util.Log.w(TAG, "WebView non disponible — localStorage ignoré");
                    }
                } catch (Exception e) {
                    android.util.Log.e(TAG, "localStorage ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.localStorage", e); } catch (Exception ignored) {}
                }

                android.util.Log.i(TAG, "Retour FS — finish()");
                // ✅ AJOUTÉ (20 oct 2026) — fermer les écrans de diagnostic AVANT finish() (WindowLeaked au logcat 20:24).
                try { com.pa.lcrdemo.RegisterConnectionHelper.fermerDialoguesDiagnostic("retour Field Service"); } catch (Throwable ignoredDiag) {}
                try {
                    activity.finish();
                } catch (Exception e) {
                    android.util.Log.e(TAG, "finish() ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.finish()", e); } catch (Exception ignored) {}
                    activity.moveTaskToBack(true);
                }
            });

        } catch (Exception e) {
            android.util.Log.e(TAG, "Retour FS failed: " + e.getMessage());
            try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.retourFS", e); } catch (Exception ignored) {}
            activity.moveTaskToBack(true);
        }
    }

    /**
     * Met à jour FSM (patchDataverse + lastResult) sans retourner dans FSM.
     * Appelé depuis onDeliveryEnded() — le chauffeur reste dans l'APK.
     */
    private void mettreAJourFieldService(String woNum, String woIdGuid,
                                          String status, String extraJson) {
        try {
            String net = "", gross = "", ticket = "";
            try {
                JSONObject d = new JSONObject(extraJson != null ? extraJson : "{}");
                JSONObject result = d.optJSONObject("result");
                if (result != null) {
                    net    = String.valueOf(result.optDouble("fs_net_l",   0));
                    gross  = String.valueOf(result.optDouble("fs_gross_l", 0));
                    ticket = result.optString("ticket_no", "");
                    if (ticket.isEmpty()) ticket = result.optString("sale_no", "");
                    try {
                        result.put("ticket_no", ticket);
                        result.put("sale_no", ticket);
                        extraJson = d.toString();
                    } catch (Exception eNestedFixB) {
                        android.util.Log.w(TAG, "Injection ticket dans payload (retournerFieldService B) ERR (non-bloquant): " + eNestedFixB.getMessage());
                    }
                    boolean stale  = d.optBoolean("stale", false);
                    double fsNet   = result.optDouble("fs_net_l",   0);
                    double fsGross = result.optDouble("fs_gross_l", 0);
                    if (stale || fsNet == 0 || fsGross == 0) {
                        JSONObject tick = d.optJSONObject("tick");
                        if (tick != null) {
                            double tn = tick.optDouble("net",   0);
                            double tg = tick.optDouble("gross", 0);
                            if (tn > 0 && tg > 0) { net = String.valueOf(tn); gross = String.valueOf(tg); }
                        }
                    }
                } else {
                    net   = String.valueOf(d.optDouble("net",   0));
                    gross = String.valueOf(d.optDouble("gross", 0));
                }
            } catch (Exception ignored) {}

            String woGuid = (woIdGuid != null && !woIdGuid.isEmpty()) ? woIdGuid : "";
            woGuid = woGuid.replace("{", "").replace("}", "");

            // Sauvegarder lastResult
            JSONObject lastResult = new JSONObject();
            lastResult.put("wonum",  woNum  != null ? woNum  : "");
            lastResult.put("woid",   woGuid);
            lastResult.put("net",    net);
            lastResult.put("gross",  gross);
            lastResult.put("ticket", ticket);
            lastResult.put("status", status != null ? status : "ok");
            lastResult.put("ts",     System.currentTimeMillis());
            if (extraJson != null) {
                try { lastResult.put("payload", new JSONObject(extraJson)); } catch (Exception ignored) {}
            }
            lastResultJson   = lastResult.toString();
            lastResultWoNum  = woNum;
            lastResultWoGuid = woGuid;
            lastResultTs     = System.currentTimeMillis();
            com.pa.lcrdemo.LcrHttpService.lastResultJson = lastResult.toString();
            android.util.Log.i(TAG, "last-result sauvegardé: wonum=" + woNum
                + " net=" + net + " gross=" + gross + " ticket=" + ticket);

            // Patch Dataverse (msdyn_workordersummary) sans finish()
            final String fNet = net, fGross = gross, fTicket = ticket;
            final String fGuid = woGuid, fWoNum = woNum, fStatus = status;
            patchDataverse(fGuid, fWoNum, fNet, fGross, fTicket, fStatus);

        } catch (Exception e) {
            android.util.Log.e(TAG, "mettreAJourFieldService ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.mettreAJourFieldService", e); } catch (Exception ignored) {}
        }
    }

    // =========================================================
    // Logging helpers
    // =========================================================

    private void logDeliveryStart(String serialId, String woNum, String btMac,
                                   Integer node, String produit, String preset) {
        if (deliveryStore == null || serialId == null || serialId.isEmpty()) return;
        try {
            JSONObject d = new JSONObject();
            d.put("woNum",   woNum   != null ? woNum   : "");
            d.put("btMac",   btMac   != null ? btMac   : "");
            d.put("node",    node    != null ? node    : 0);
            d.put("produit", produit != null ? produit : "");
            d.put("preset",  preset  != null ? preset  : "");
            d.put("source",  "DEEPLINK_FS");
            d.put("ts",      System.currentTimeMillis());

            deliveryStore.upsertSummaryAsync(
                serialId, woNum != null ? woNum : "DEEPLINK",
                null, "DEEPLINK_START", DeliveryLogStore.SOURCE_API,
                null, null, null);

            // ✅ RETIRÉ (27 août 2026, demande Paul — "c'est exactement ce
            // que j'ai après installation" — confirmé que le correctif
            // précédent (try/catch) n'empêche pas l'erreur elle-même,
            // seulement sa conséquence de plantage) — openAttemptAsync()
            // ici exige une ligne delivery_summary(serial_id, ticket_no)
            // déjà existante (contrainte FOREIGN KEY), mais ticket_no vaut
            // ici le numéro de WO, jamais un vrai ticket — cette écriture
            // échouait à CHAQUE appel, par conception, peu importe l'ordre
            // ou le timing. upsertSummaryAsync ci-dessus capture déjà
            // l'essentiel ("livraison démarrée") sans dépendre de cette
            // contrainte fragile — retiré plutôt que rafistolé encore.
        } catch (Exception ignored) {}
    }

    private void logDeliveryEnd(String serialId, String woNum, String jobId,
                                 String outcome, String resultJson, String errorJson) {
        if (deliveryStore == null || serialId == null || serialId.isEmpty()) return;
        // ✅ CORRIGÉ (27 août 2026, demande Paul — "si on est plus dans la
        // fiche de départ pour x raison, il n'y a aucun dépôt payload dans
        // le champ résumé") — trouvé : cette écriture indexait toujours
        // par woNum, jamais le vrai ticket_no du registre — alors que
        // resultJson (extraJson) contient déjà le vrai ticket_no à
        // l'intérieur (construit par api_deliveryJobGet()). Si le chemin
        // normal de complétion (DeliveryController, indexé par le vrai
        // ticket_no) n'atteint jamais son écriture pour une raison
        // quelconque (contexte de livraison perdu), cette ligne-ci —
        // indexée par woNum — devenait la SEULE trace, mais introuvable
        // par toute recherche basée sur le vrai ticket (comme
        // getLatestResultByTicketNo() construite hier). Extrait le vrai
        // ticket_no du payload quand disponible, repli sur woNum sinon.
        String ticketNoReel = woNum;
        if (resultJson != null && !resultJson.trim().isEmpty()) {
            try {
                org.json.JSONObject rj = new org.json.JSONObject(resultJson);
                String t = rj.optString("ticket_no", null);
                if (t != null && !t.trim().isEmpty() && !"0".equals(t.trim())) {
                    ticketNoReel = t.trim();
                }
            } catch (Exception ignored) {}
        }
        deliveryStore.upsertSummaryAsync(
            serialId, ticketNoReel != null ? ticketNoReel : "DEEPLINK",
            null, outcome, DeliveryLogStore.SOURCE_API,
            jobId, resultJson, errorJson);

        // ✅ AJOUTÉ (27 août 2026) — garder lastKnownTicketNo synchro avec la
        // clé réelle de delivery_summary, pour que logEvent()/logError()
        // appelés juste après (ex: dans logError()) utilisent la même clé.
        if (ticketNoReel != null && !ticketNoReel.trim().isEmpty()) {
            lastKnownTicketNo.put(ticketCacheKey(serialId, woNum), ticketNoReel.trim());
        }
    }

    private void logEvent(String serialId, String woNum, String level,
                           String type, String message, String dataJson) {
        if (deliveryStore == null || serialId == null || serialId.isEmpty()) return;
        try {
            // ✅ CORRIGÉ (27 août 2026, demande Paul) — utilisait woNum brut,
            // qui ne correspond plus à la clé delivery_summary une fois que
            // logDeliveryEnd() a re-clé la ligne sous le vrai ticket_no →
            // contrainte FOREIGN KEY échouait, attemptId=-1, événement
            // sauté. Résout via lastKnownTicketNo (alimenté par
            // pollJobUntilDone à chaque tick), avec repli sur woNum tant
            // que le vrai ticket n'est pas encore connu — à ce moment la
            // ligne existe encore sous woNum (créée par logDeliveryStart).
            String ticketKey = lastKnownTicketNo.getOrDefault(
                ticketCacheKey(serialId, woNum), woNum != null ? woNum : "DEEPLINK");
            deliveryStore.openAttemptAsync(
                serialId, ticketKey,
                DeliveryLogStore.SOURCE_API, null, attemptId ->
                    deliveryStore.addEventAsync(
                        attemptId, level, type, message, dataJson));
        } catch (Exception ignored) {}
    }

    // 21 oct 2026 — livraisons 368/369/372 : CMD_RUN accepté mais le registre n'a jamais
    // démarré (jamais « livraison active ») puis « preset atteint » à 0 L. Retourne true si
    // le cas est détecté ET traité (ligne d'armement mise de côté, rien envoyé à Dataverse,
    // chauffeur averti) : l'appelant ne doit alors PAS finaliser.
    private boolean traiterRunNonDemarre(com.pa.lcr.lcp.DeliveryController dc, String jobId,
                                         String serialId, String woNum, int node) {
        try {
            if (dc == null || dc.registreADemarreApresRun(jobId)) return false;
            final String detail = "CMD_RUN envoyé il y a " + (dc.msDepuisRun() / 1000) + " s, le registre n'a jamais indiqué « livraison active » — "
                + dc.resumeDernierTick();
            com.pa.lcr.lcp.log.LogBus.api(node, "[ÉTAPE 3/5 ⚠ NON DÉMARRÉE] " + detail
                + " — livraison NON finalisée, rien envoyé à Dataverse — jobId=" + jobId);
            logError(serialId, woNum, "RUN_NON_DEMARRE", detail);
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbRnd = new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(activity);
            try {
                dbRnd.marquerRunNonDemarre(activity, jobId, detail);
            } finally {
                try { dbRnd.close(); } catch (Exception ignoredClose) {}
            }
            try { new ActiveDeliveryStore(activity).clear(); } catch (Exception ignoredAds) {}
            activity.runOnUiThread(() -> {
                try {
                    if (activity.isFinishing()) return;
                    new android.app.AlertDialog.Builder(activity)
                        .setTitle("Le registre n'a pas démarré")
                        .setMessage("Le registre a reçu l'ordre de démarrer mais n'a pas lancé la livraison. "
                            + "Aucun volume n'a été enregistré ni envoyé.\n\nRelancez la livraison.")
                        .setPositiveButton("OK", null)
                        .show();
                } catch (Exception ignoredDlg) {}
            });
            return true;
        } catch (Exception e) {
            android.util.Log.w(TAG, "traiterRunNonDemarre ERR (non-bloquant): " + e.getMessage());
            return false;
        }
    }

    private void logError(String serialId, String woNum, String code, String message) {
        // Écran simplifié : compte les échecs de détection / connexion du registre (trombone d'aide)
        try {
            if ("REGISTER_NOT_READY".equals(code) || "MEDIA_NOT_READY".equals(code)
                    || "BT_CONNECT_ERROR".equals(code) || "REGISTER_INVALID".equals(code)) {
                SimplifiedUiState.signalerEchecDeepLink(woNum, 1);
            } else if ("NO_TRANSPORT".equals(code)) {
                SimplifiedUiState.signalerEchecDeepLink(woNum, SimplifiedConfig.DEEPLINK_ECHECS_AVANT_ALERTE);
            }
        } catch (Throwable ignored) {}
        if (deliveryStore == null) return;
        try {
            String errorJson = new JSONObject()
                .put("code",    code)
                .put("message", message != null ? message : "")
                .put("ts",      System.currentTimeMillis())
                .toString();
            logDeliveryEnd(serialId, woNum, null, "ERROR", null, errorJson);
            logEvent(serialId, woNum, DeliveryLogStore.LEVEL_ERROR, code, message, errorJson);
        } catch (Exception ignored) {}
    }

    // =========================================================
    // Patch Dataverse
    // =========================================================

    // 📝 NOTE POUR FUTUR CHANTIER (11 août 2026, demande Paul — "dans
    // Dataverse on enverra que les choses principales et les
    // particularités car on veut intégrer l'IA dans la lecture des logs")
    //
    // Idée validée avec Paul, PAS ENCORE implémentée — juste notée ici pour
    // ne pas l'oublier :
    //
    // Plutôt que d'envoyer le bruit brut complet, envoyer vers Dataverse un
    // RÉSUMÉ STRUCTURÉ par livraison/session, dans une NOUVELLE TABLE
    // DATAVERSE DÉDIÉE (pas un champ JSON ajouté à une table existante) :
    //   - Les infos essentielles (ticket, WO, net/gross, timestamps, etc.)
    //   - Les "particularités" — définies avec Paul comme : niveau ERROR +
    //     WARN + changements d'état inhabituels (ex. déconnexions) — PAS le
    //     bruit de routine (STATUS répété, CUMUL-WO vide, etc.)
    //
    // Déclencheur : configurable, les trois options suivantes doivent être
    // possibles selon le besoin :
    //   1) À la fin de chaque livraison complétée
    //   2) Périodiquement pendant la session (ex. toutes les X minutes)
    //   3) Sur demande manuelle (bouton)
    //
    // But final : que ce résumé structuré (et non le log brut complet)
    // serve de base à une future lecture/analyse par IA — donc le format
    // doit rester assez condensé et structuré pour être digeste, plutôt
    // que de reproduire des milliers de lignes répétitives.
    //
    // Points à trancher avant de commencer l'implémentation : le schéma
    // exact de la nouvelle table Dataverse, et où précisément dans le code
    // brancher chacun des trois déclencheurs.

    void patchDataverse(String woGuid, String woNum,
                                 String net, String gross, String ticket,
                                 String status) {
        if (woGuid == null || woGuid.isEmpty()) {
            android.util.Log.w(TAG, "patchDataverse: GUID vide — ignoré");
            return;
        }

        // ✅ Bloquer si net=0 et status=erreur — ne jamais écraser avec des données vides
        double netVal = 0;
        try { netVal = net != null ? Double.parseDouble(net) : 0; } catch (Exception ignored) {}
        if (netVal == 0 && status != null && status.startsWith("erreur")) {
            android.util.Log.w(TAG, "patchDataverse: net=0 + status=" + status + " — ignoré");
            return;
        }

        String deliveryUid = "";
        try {
            if (lastResultJson != null) {
                JSONObject j = new JSONObject(lastResultJson);
                JSONObject payload = j.optJSONObject("payload");
                if (payload != null) {
                    JSONObject result = payload.optJSONObject("result");
                    if (result != null) deliveryUid = result.optString("delivery_uid", "");
                }
            }
        } catch (Exception ignored) {}

        // ✅ CORRIGÉ (28 août 2026, demande Paul — "elle devient que
        // sécurité et ne doit avoir une deuxième ou Xième fois dans le wo
        // et dataverse") — trouvé : le repli utilisait un TIMESTAMP
        // (woNum + "-" + currentTimeMillis()), différent à chaque appel.
        // Si patchDataverse() est appelé deux fois pour la même livraison
        // (une fois automatique à la fin, une fois en filet de sécurité
        // au clic du bouton bleu), chaque appel générait sa PROPRE clé —
        // deux entrées séparées dans la file, potentiellement deux PATCH
        // distincts. Construit maintenant de façon déterministe
        // (wo_num + "-" + ticket) — même patron que pushDeliveryRow()
        // ailleurs — pour que les deux appels ciblent TOUJOURS la même
        // clé, garantissant un vrai UPSERT, jamais un doublon.
        final String fDeliveryUid = !deliveryUid.isEmpty()
            ? deliveryUid
            : (woNum != null ? woNum : "wo") + "-" + (ticket != null && !ticket.isEmpty() ? ticket : "0");

        try {
            DeliveryResultQueueDb queueDb = new DeliveryResultQueueDb(activity);
            // ✅ FIX : ce PATCH s'exécute automatiquement à la FIN DE CHAQUE
            // LIVRAISON (pas seulement via le bouton Retour WO) — c'était la
            // vraie cause de l'effacement de l'historique dans Field Service :
            // il appelait patchSummary() (écrase tout) au lieu de la version
            // consolidée (fusion+ETag) qu'on vient de construire pour
            // retournerAuWorkOrder(). Marqué "consolidated" pour que
            // DeliverySyncWorker utilise aussi la bonne méthode en cas de retry.
            JSONObject queuePayload = new JSONObject();
            queuePayload.put("consolidated", true);
            queuePayload.put("workOrderId", woGuid.replace("{", "").replace("}", ""));
            queuePayload.put("woNum",       woNum   != null ? woNum   : "");
            queuePayload.put("deliveryUid", fDeliveryUid);
            queueDb.upsertPending(fDeliveryUid, queuePayload.toString());
            android.util.Log.i(TAG, "patchDataverse: ajouté à la queue offline (consolidated)");
            com.pa.lcrdemo.dataverse.DeliverySyncScheduler.triggerNow(activity);
        } catch (Exception e) {
            android.util.Log.e(TAG, "Queue ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.Queue", e); } catch (Exception ignored) {}
        }

        // ✅ (fix 31 juillet 2026, découvert en validant l'exhaustivité du verrou global
        // demandé par Paul) — ce site MSAL avait été MANQUÉ lors de l'ajout initial du
        // verrou. Flux ASYNCHRONE (pas de CountDownLatch bloquant) — donc `.lock()` posé
        // ici et `.unlock()` posé dans CHACUN des 3 callbacks terminaux ci-dessous (succès
        // token, erreur token, erreur init), pas un simple bloc synchronized qui ne
        // protégerait rien à travers ces frontières asynchrones.
        try {
            MsalTokenProvider.MSAL_SERIAL_LOCK.acquire();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            android.util.Log.w(TAG, "patchDataverse: acquire() interrompu — abandon");
            return;
        }
        MsalTokenProvider tokenProvider = new MsalTokenProvider(activity);
        tokenProvider.init(new MsalTokenProvider.InitCallback() {
            @Override
            public void onReady() {
                tokenProvider.acquireTokenSilentFromWorker(new MsalTokenProvider.TokenCallback() {
                    @Override
                    public void onSuccess(String accessToken) {
                        // Token obtenu — l'état MSAL n'est plus en jeu, libérer le verrou
                        // avant l'envoi HTTP (qui peut prendre plusieurs secondes).
                        MsalTokenProvider.MSAL_SERIAL_LOCK.release();
                        safeExecute(() -> {
                            try {
                                // ✅ FIX : patchSummaryConsolidated() au lieu de patchSummary()
                                // — lit d'abord les livraisons locales fraîches (pas juste
                                // cette livraison-ci), pour que le PATCH fusionne avec
                                // l'historique existant côté Dataverse au lieu de l'écraser.
                                String guidClean = woGuid.replace("{", "").replace("}", "");
                                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb lcrDb =
                                    new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(activity);
                                org.json.JSONArray livraisons = new org.json.JSONArray();
                                try {
                                    java.util.List<com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow> rows =
                                        lcrDb.getAllForWo(woNum);
                                    for (com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow r : rows) {
                                        if (r.netL > 0 || "ANNULATION".equals(r.type)) {
                                            org.json.JSONObject entry = new org.json.JSONObject();
                                            entry.put("ticket_no", r.ticketNo != null ? r.ticketNo : "");
                                            entry.put("net_l",     r.netL);
                                            entry.put("gross_l",   r.grossL);
                                            entry.put("type",      r.type != null ? r.type : "");
                                            entry.put("end_utc",   r.endUtc != null ? r.endUtc : "");
                                            livraisons.put(entry);
                                        }
                                    }
                                } finally {
                                    try { lcrDb.close(); } catch (Exception ignored) {}
                                }
                                if (livraisons.length() == 0) {
                                    // Filet de sécurité — au moins CETTE livraison si la BD locale
                                    // n'en connaît aucune pour une raison quelconque
                                    org.json.JSONObject entry = new org.json.JSONObject();
                                    entry.put("ticket_no", ticket != null ? ticket : "");
                                    entry.put("net_l",     net    != null ? Double.parseDouble(net)   : 0);
                                    entry.put("gross_l",   gross  != null ? Double.parseDouble(gross) : 0);
                                    entry.put("type",      "ORIGINAL");
                                    livraisons.put(entry);
                                }
                                WorkOrderUpdater.patchSummaryConsolidated(
                                    accessToken, guidClean, woNum, livraisons);
                                android.util.Log.i(TAG, "patchDataverse MSAL: OK (consolidated) — wonum=" + woNum);
                                try {
                                    DeliveryResultQueueDb qdb = new DeliveryResultQueueDb(activity);
                                    java.util.List<DeliveryResultQueueDb.QueueItem> items =
                                        qdb.listPending(5);
                                    for (DeliveryResultQueueDb.QueueItem item : items) {
                                        if (fDeliveryUid.equals(item.deliveryUid)) {
                                            qdb.markSent(item.id);
                                            break;
                                        }
                                    }
                                } catch (Exception ignored) {}
                            } catch (Exception e) {
                                android.util.Log.w(TAG, "patchDataverse PATCH ERR (probablement hors ligne) — "
                                    + "mise en file pour retry automatique: " + e.getMessage());
                                try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.patchDataverse", e); } catch (Exception ignored) {}
                                // ✅ AJOUTÉ (8 sept 2026, demande Paul) — ce
                                // chemin (patchDataverse, variante MSAL) ne
                                // faisait que loguer l'échec, sans jamais
                                // mettre en file — contrairement au bouton
                                // bleu et à la fin de livraison automatique,
                                // qui avaient déjà ce filet. Même mécanisme
                                // exact ici.
                                try {
                                    org.json.JSONObject queuePayloadMsal = new org.json.JSONObject();
                                    queuePayloadMsal.put("consolidated", true);
                                    queuePayloadMsal.put("workOrderId", woGuid != null ? woGuid : "");
                                    queuePayloadMsal.put("woNum", woNum != null ? woNum : "");
                                    String queueUidMsal = fDeliveryUid != null && !fDeliveryUid.isEmpty()
                                        ? fDeliveryUid
                                        : (woNum != null ? woNum : "wo") + "-consolidated-" + System.currentTimeMillis();
                                    queuePayloadMsal.put("deliveryUid", queueUidMsal);
                                    DeliveryResultQueueDb queueDbMsal = new DeliveryResultQueueDb(activity);
                                    try {
                                        queueDbMsal.upsertPending(queueUidMsal, queuePayloadMsal.toString());
                                    } finally {
                                        try { queueDbMsal.close(); } catch (Exception ignored) {}
                                    }
                                    com.pa.lcrdemo.dataverse.DeliverySyncScheduler.triggerNow(activity);
                                    android.util.Log.i(TAG, "patchDataverse MSAL — mise en file OK, retry dès réseau dispo");
                                } catch (Exception eQueueMsal) {
                                    android.util.Log.w(TAG, "patchDataverse MSAL — mise en file ERR: " + eQueueMsal.getMessage());
                                }
                            }
                        });
                    }
                    @Override
                    public void onError(Exception e) {
                        MsalTokenProvider.MSAL_SERIAL_LOCK.release();
                        android.util.Log.w(TAG, "patchDataverse token ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.patchDataverse", e); } catch (Exception ignored) {}
                    }
                });
            }
            @Override
            public void onError(Exception e) {
                MsalTokenProvider.MSAL_SERIAL_LOCK.release();
                android.util.Log.w(TAG, "patchDataverse MSAL init ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "DeepLinkHandler.patchDataverse", e); } catch (Exception ignored) {}
            }
        });
    }

    private static String buildErrorJson(String code, String message) {
        try {
            return new JSONObject()
                .put("error_code",    code)
                .put("error_message", message != null ? message : "")
                .put("ts",            System.currentTimeMillis())
                .toString();
        } catch (Exception e) {
            return "{\"error_code\":\"" + code + "\"}";
        }
    }

    // ✅ AJOUTÉ (9 oct 2026, demande Paul) — nettoie un GUID reçu par deep link : null → "",
    // sans espaces ni accolades (même nettoyage que woid à l'écriture, voir onDeliveryEnded).
    private static String nettoyerGuidDeepLink(String s) {
        if (s == null) return "";
        return s.trim().replace("{", "").replace("}", "");
    }

    // ✅ AJOUTÉ (9 oct 2026, demande Paul) — stopid / productid d'une livraison. Ne retient
    // JAMAIS une valeur d'un autre WO, et ne remplace jamais une valeur non vide par du vide :
    //   1) la ligne de CETTE livraison (job_id) si elle existe déjà,
    //   2) la livraison courante (ActiveDeliveryStore) si c'est le même WO,
    //   3) le tab (getCurrentStopId / getCurrentProductId, valides seulement pour son WO).
    // Retourne toujours {stopid, productid}, jamais null, "" si inconnu. Lecture BD seulement :
    // aucun appel au registre, jamais utilisé pendant le tick RUNNING_FLOWING.
    private String[] guidsLivraison(String jobId, String woNum, RegisterTabFragment tab) {
        String stop = "";
        String prod = "";
        if (jobId != null && !jobId.isEmpty()) {
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbG = null;
            try {
                dbG = new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(activity);
                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow rowG = dbG.getByJobId(jobId);
                if (rowG != null) {
                    if (rowG.stopid != null) stop = rowG.stopid;
                    if (rowG.productid != null) prod = rowG.productid;
                }
            } catch (Exception e) {
                android.util.Log.w(TAG, "guidsLivraison (ligne job) ERR (non-bloquant): " + e.getMessage());
            } finally {
                if (dbG != null) { try { dbG.close(); } catch (Exception ignored) {} }
            }
        }
        if ((stop.isEmpty() || prod.isEmpty()) && woNum != null && !woNum.isEmpty()) {
            try {
                ActiveDeliveryStore.ActiveDelivery adG = new ActiveDeliveryStore(activity).load();
                if (adG != null && woNum.equals(adG.woNum)) {
                    if (stop.isEmpty() && adG.stopid != null) stop = adG.stopid;
                    if (prod.isEmpty() && adG.productid != null) prod = adG.productid;
                }
            } catch (Exception e) {
                android.util.Log.w(TAG, "guidsLivraison (store) ERR (non-bloquant): " + e.getMessage());
            }
        }
        if (tab != null && (stop.isEmpty() || prod.isEmpty())) {
            try {
                if (stop.isEmpty()) stop = tab.getCurrentStopId();
                if (prod.isEmpty()) prod = tab.getCurrentProductId();
            } catch (Exception e) {
                android.util.Log.w(TAG, "guidsLivraison (tab) ERR (non-bloquant): " + e.getMessage());
            }
        }
        return new String[]{stop != null ? stop : "", prod != null ? prod : ""};
    }

    /** Champs d'imputabilité posés à l'armement (voir buildArmementPayloadExtra) à conserver dans le JSON/ligne de fin. */
    private static final String[] CLES_IMPUTABILITE = {
        "produit_choisi_par_chauffeur", "produit_registre_choisi", "produit_demande_fieldservice",
        "produit_identique_deeplink", "produit_force_volontairement", "produit_demande_deeplink", "produit_force_ts_ms",
        "registre_substitue_par_chauffeur", "registre_demande_deeplink",
        "produit_no_requested", "preset_requested_deeplink", "modifie_apres_mismatch_chauffeur"
    };

    /** Recopie dans {@code cible} les champs d'imputabilité de la ligne d'armement (même job_id). Jamais bloquant. */
    private void reporterImputabiliteArmement(JSONObject cible, String jobId) {
        if (cible == null || jobId == null || jobId.isEmpty()) return;
        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb db = null;
        try {
            db = new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(activity);
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow row = db.getByJobId(jobId);
            if (row == null || row.payloadJson == null || row.payloadJson.isEmpty()) return;
            JSONObject src = new JSONObject(row.payloadJson);
            for (String k : CLES_IMPUTABILITE) {
                if (src.has(k) && !cible.has(k)) cible.put(k, src.get(k));
            }
        } catch (Exception e) {
            android.util.Log.w(TAG, "reporterImputabiliteArmement ERR (non-bloquant): " + e.getMessage());
        } finally {
            if (db != null) { try { db.close(); } catch (Exception ignored) {} }
        }
    }

    // ✅ AJOUTÉ (14 sept 2026, demande Paul — "on fait une sortie de
    // boucle pour prendre en compte le changement du produit et preset,
    // on saisi dans support et dataverse ce que le livreur a changé dans
    // le produit et preset, on veut les tenir accountable mais aussi
    // donner du lousse sur ce qu'il livre") — compare, au moment de
    // l'armement, ce qui est RÉELLEMENT envoyé (fProduct/fPresetD —
    // potentiellement corrigé par le chauffeur via startNewDeliveryC()
    // après un dialogue PRODUIT_MISMATCH/PRESET_MISMATCH) contre la
    // demande D'ORIGINE du deep link (tabArmRef.getCurrentProduitDeepLink()/
    // getCurrentPresetDeepLink(), jamais modifiés après prefillFromDeepLink()).
    // Si différent : log Support immédiat (traçabilité — "accountable")
    // ET champs ajoutés au même payload JSON déjà utilisé pour
    // preset_requested (COL_PAYLOAD_JSON, construirePayloadInterne) — donc
    // déjà présents dans le PATCH Dataverse existant, sans nouvelle
    // colonne ni nouveau mécanisme de sync. Aucun blocage, aucune
    // confirmation supplémentaire exigée du chauffeur ("du lousse") — la
    // livraison se poursuit normalement, seule la trace change.
    private String buildArmementPayloadExtra(RegisterTabFragment tabArmRef, String jobId,
                                              int fProduct, double fPresetD, int node,
                                              String descArmPourJson, String codeArmPourJson, int typeArmPourJson) {
        // ✅ CORRIGÉ (23 sept 2026, demande Paul — "je veux le payload
        // complet produit, type produit, code produit, preset, etc.
        // dans le payload") — trouvé : ce builder retournait un JSON
        // minimal ({status, job_id} seulement) dans le cas normal
        // (aucun mismatch chauffeur), alors que les vraies valeurs
        // (desc/code/type) sont déjà résolues et disponibles au point
        // d'appel, déjà écrites correctement dans les colonnes
        // structurées de la BD — seul le JSON texte payload_complet ne
        // les reprenait jamais. Base enrichie maintenant avec ces
        // champs, dans tous les cas, pas seulement le cas mismatch.
        String base;
        try {
            JSONObject baseObj = new JSONObject();
            baseObj.put("status", "RUNNING_FLOWING");
            baseObj.put("job_id", jobId);
            baseObj.put("active_product", fProduct);
            if (descArmPourJson != null && !descArmPourJson.isEmpty()) baseObj.put("active_product_description", descArmPourJson);
            if (codeArmPourJson != null && !codeArmPourJson.isEmpty()) baseObj.put("active_product_code", codeArmPourJson);
            if (typeArmPourJson >= 0) baseObj.put("active_product_type", typeArmPourJson);
            baseObj.put("preset_requested", fPresetD);
            base = baseObj.toString();
        } catch (Exception eBase) {
            base = "{\"status\":\"RUNNING_FLOWING\",\"job_id\":\"" + jobId + "\"}";
        }
        if (tabArmRef == null) return base;
        // ✅ AJOUTÉ (18 nov 2026) — registre choisi par le chauffeur à la place de celui du deep link : imputable aussi.
        try {
            String sub = registreSubstitueDe;
            if (sub != null && !sub.isEmpty()) {
                JSONObject ps = new JSONObject(base);
                ps.put("registre_substitue_par_chauffeur", true);
                ps.put("registre_demande_deeplink", sub);
                base = ps.toString();
                com.pa.lcr.lcp.log.LogBus.api(node, "[REGISTRE-IMPUTABLE] chauffeur responsable — registre utilisé à la place de " + sub);
            }
        } catch (Exception eSub) {
            android.util.Log.w(TAG, "imputabilité registre ERR (non-bloquant): " + eSub.getMessage());
        }
        // ✅ AJOUTÉ (17 nov 2026, demande Paul) — le chauffeur a choisi lui-même le produit (mot de passe) : il est imputable de ce qu'il livre.
        try {
            String choisi = tabArmRef.getProduitChoisiParChauffeur();
            if (choisi != null && !choisi.isEmpty()) {
                JSONObject pi = new JSONObject(base);
                pi.put("produit_choisi_par_chauffeur", true);
                pi.put("produit_registre_choisi", choisi);
                pi.put("produit_demande_fieldservice", tabArmRef.descriptionProduitDemandePourSimplifie());
                // ✅ AJOUTÉ (19 nov 2026, demande Paul — « ajouter dans le json que le produit n'est pas identique au deeplink
                // et que le livreur a volontairement forcé un produit de livraison »)
                boolean differe = tabArmRef.produitDifferentDuDeeplink();
                pi.put("produit_identique_deeplink", !differe);
                pi.put("produit_force_volontairement", differe);
                pi.put("produit_demande_deeplink", tabArmRef.getCurrentProduitDeepLink() != null ? tabArmRef.getCurrentProduitDeepLink() : "");
                pi.put("produit_force_ts_ms", System.currentTimeMillis());
                base = pi.toString();
                com.pa.lcr.lcp.log.LogBus.api(node, "[PRODUIT-IMPUTABLE] chauffeur responsable — registre=\"" + choisi
                    + "\" ; demandé FieldService=\"" + tabArmRef.descriptionProduitDemandePourSimplifie() + "\"");
            }
        } catch (Exception eImp) {
            android.util.Log.w(TAG, "imputabilité produit ERR (non-bloquant): " + eImp.getMessage());
        }
        try {
            String produitDeepLink = tabArmRef.getCurrentProduitDeepLink();
            String presetDeepLink  = tabArmRef.getCurrentPresetDeepLink();
            int produitDeepLinkInt = -1;
            double presetDeepLinkD = -1.0;
            try { if (produitDeepLink != null && !produitDeepLink.trim().isEmpty())
                produitDeepLinkInt = Integer.parseInt(produitDeepLink.trim()); } catch (Exception ignored) {}
            try { if (presetDeepLink != null && !presetDeepLink.trim().isEmpty())
                presetDeepLinkD = Double.parseDouble(presetDeepLink.trim()); } catch (Exception ignored) {}

            boolean produitModifie = produitDeepLinkInt >= 0 && produitDeepLinkInt != fProduct;
            boolean presetModifie  = presetDeepLinkD >= 0 && Math.abs(presetDeepLinkD - fPresetD) > 0.05;
            if (!produitModifie && !presetModifie) return base;

            JSONObject p = new JSONObject(base);
            if (produitModifie) p.put("produit_no_requested", produitDeepLinkInt);
            if (presetModifie)  p.put("preset_requested_deeplink", presetDeepLinkD);
            p.put("modifie_apres_mismatch_chauffeur", true);

            String raison = "produit demandé(deep link)=" + produitDeepLinkInt + " → livré=" + fProduct
                + ", preset demandé(deep link)=" + presetDeepLinkD + "L → livré=" + fPresetD + "L";
            android.util.Log.i(TAG, "[LIVREUR-MODIF] " + raison);
            com.pa.lcr.lcp.log.LogBus.api(node, "[LIVREUR-MODIF] " + raison);
            return p.toString();
        } catch (Exception e) {
            android.util.Log.w(TAG, "buildArmementPayloadExtra ERR (non-bloquant): " + e.getMessage());
            return base;
        }
    }
}
