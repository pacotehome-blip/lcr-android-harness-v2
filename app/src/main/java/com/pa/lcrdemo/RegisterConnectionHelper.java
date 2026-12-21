package com.pa.lcrdemo;

// ═══════════════════════════════════════════════════════════════
// COMPATIBILITÉ ANDROID : API 28 (Android 9) → API 35 (Android 15)
// Tester sur Android 9 (192.168.134.105) ET Android 15 (R52X508K2DR)
// ═══════════════════════════════════════════════════════════════

import android.content.Intent;
import android.util.Log;
import android.widget.TextView;

import com.pa.lcr.lcp.MultiRegisterApiFacadeImpl;
import com.pa.lcr.lcp.RegisterSessionManager;
import com.pa.lcr.lcp.storage.LcrDeliveryStatusDb;
import com.pa.lcr.lcp.transport.TransportIo;

/**
 * RegisterConnectionHelper — Validation et diagnostic de connexion au registre LCR.
 *
 * Appelé depuis DeepLinkHandler, RegisterTabFragment et tout autre point
 * qui doit communiquer avec le registre.
 *
 * Flux de validation :
 *   1. Vérifier io.isOpen() sur le transport existant
 *   2. Vérifier api_tickSnapshot() sur le controller
 *   3. Si l'un ou l'autre échoue → 4 étapes de diagnostic avec dialog progressif
 *   4. Dialog final avec boutons : Réessayer / Redémarrer APK / Envoyer courriel
 *
 * Contexte (woNum, ticketNo, node, serialId) lu depuis LcrDeliveryStatusDb.
 *
 * TODO — Amélioration future: envoyer via webhook Teams
 *   Canal: Filgo-Sonic Support / Power Automate Flow
 *   Voir session 6 — plan intégration Teams via Azure
 *
 * TODO — Amélioration future: Backup/Restore tablette
 *   Permettre export/import de LcrDeliveryStatusDb pour reprise sur nouvelle tablette
 *   Voir session 6 — plan intégration Dataverse comme source distante
 */
public class RegisterConnectionHelper {

    private static final String TAG = "RegisterConnHelper";
    private static final String SUPPORT_EMAIL = "paul-andre.cote@filgo.ca";
    // ✅ Guard anti-double diagnostic
    private static volatile boolean diagnosticEnCours = false;

    // ✅ FIX (2026-07-29, preuve logcat 00:38) : horodatage du diagnostic en
    // cours. lancerDiagnosticForce() faisait "reset guard et relance" de façon
    // INCONDITIONNELLE — n'importe quel appelant pouvait donc démarrer un 2e
    // diagnostic par-dessus un 1er encore actif.
    //
    // Observé : diagnostic #1 lancé par DeepLinkHandler (contexte deep link
    // complet), puis #2 lancé par connectThisRegister → validerConnexion
    // (surcharge 4 args, deepLinkHandler=null) qui écrase le guard. Les deux
    // boucles d'étape 3 tournent en parallèle et se ferment mutuellement les
    // sockets — d'où "tentative 1/2/3" en double dans le log, "api_btActivate
    // (already open)" répété, et "Registre non trouvé sur BT ou USB" alors que
    // le matériel était rebranché. En prime, celui qui termine en dernier est
    // celui SANS contexte deep link, donc la relance automatique de la
    // livraison ne se déclenche jamais et le dialog Continuer/Annuler
    // n'apparaît pas.
    //
    // On refuse désormais un diagnostic concurrent, SAUF si le précédent est
    // plus vieux que DIAGNOSTIC_STALE_MS — auquel cas on considère le drapeau
    // comme coincé (c'est le scénario pour lequel la variante "Force" avait
    // été créée) et on reprend la main.
    private static volatile long diagnosticStartMs = 0L;

    /** Au-delà de ce délai, un diagnostic "en cours" est considéré comme coincé.
     *  Marge large : 3 tentatives × (btActivate + connectAuto + attentes) peut
     *  dépasser 60s sur Android 9. */
    private static final long DIAGNOSTIC_STALE_MS = 90_000L;

    // ✅ AJOUTÉ (20 oct 2026, demande Paul — "j'ai eu l'écran diagnostique par dessus le bouton continuer ; si
    // le registre est détecté par le BT, il faut faire disparaître l'écran diagnostique si on en a plus besoin").
    // (1) Les écrans de diagnostic (progression + échec) sont suivis ici ; dès que le registre passe CONNECTED
    //     (RegisterSessionManager → notifierEtatRegistre), ils sont fermés.
    // (2) Un écran de diagnostic n'est jamais affiché PAR-DESSUS une question posée au chauffeur (Preset déjà
    //     atteint / Bon déjà complété, DeepLinkHandler.dialogueChauffeurOuvert()) : il attend qu'elle soit
    //     répondue (120 s max) et n'apparaît pas du tout si le diagnostic est déjà fini entre-temps.
    private static final java.util.List<java.lang.ref.WeakReference<android.app.AlertDialog>> DIALOGUES_DIAG =
        new java.util.ArrayList<>();
    private static final java.util.concurrent.ConcurrentHashMap<Integer, Long> CONNECTE_DEPUIS =
        new java.util.concurrent.ConcurrentHashMap<>();

    static void enregistrerDialogueDiag(android.app.AlertDialog d) {
        if (d == null) return;
        synchronized (DIALOGUES_DIAG) { DIALOGUES_DIAG.add(new java.lang.ref.WeakReference<>(d)); }
    }

    /** Appelé par RegisterSessionManager à chaque passage CONNECTED / DISCONNECTED d'un node. */
    public static void notifierEtatRegistre(int node, boolean connecte) {
        if (connecte) {
            CONNECTE_DEPUIS.put(node, System.currentTimeMillis());
            fermerDialoguesDiagnostic("registre connecté (node=" + node + ")");
            try { MainActivity.resyncTabsApresConnexion(); } catch (Throwable ignoredSync) {}
        } else {
            CONNECTE_DEPUIS.remove(node);
        }
    }

    public static void fermerDialoguesDiagnostic(final String raison) {
        final Runnable fermer = () -> {
            int fermes = 0;
            synchronized (DIALOGUES_DIAG) {
                for (java.lang.ref.WeakReference<android.app.AlertDialog> ref : DIALOGUES_DIAG) {
                    android.app.AlertDialog d = ref.get();
                    try {
                        if (d != null && d.isShowing()) { d.dismiss(); fermes++; }
                    } catch (Exception ignored) {}
                }
                DIALOGUES_DIAG.clear();
            }
            if (fermes > 0) {
                try { com.pa.lcr.lcp.log.LogBus.api(0, "[DIAGNOSTIC] écran fermé (" + fermes + ") — " + raison); } catch (Exception ignored) {}
            }
        };
        // Sur le thread UI : immédiat (indispensable avant activity.finish(), sinon WindowLeaked).
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) fermer.run();
        else new android.os.Handler(android.os.Looper.getMainLooper()).post(fermer);
    }

    /** À appeler depuis le thread UI : exécute r maintenant, ou dès qu'aucune question chauffeur n'est ouverte. */
    private static void quandChauffeurLibre(final Runnable r) {
        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        final long fin = System.currentTimeMillis() + 120_000L;
        final Runnable[] poll = new Runnable[1];
        poll[0] = () -> {
            if (!com.pa.lcrdemo.DeepLinkHandler.dialogueChauffeurOuvert() || System.currentTimeMillis() > fin) {
                r.run();
            } else {
                h.postDelayed(poll[0], 300);
            }
        };
        poll[0].run();
    }

    /** Réinitialise le guard — appeler au démarrage APK ou si bloqué */
    public static void resetDiagnostic() {
        diagnosticEnCours = false;
        diagnosticStartMs = 0L;
    }

    private final MainActivity activity;

    public RegisterConnectionHelper(MainActivity activity) {
        this.activity = activity;
    }

    // =========================================================
    // Point d'entrée principal — valider avant toute communication
    // =========================================================

    // ✅ AJOUTÉ (14 août 2026, demande Paul — "la connexion avec le
    // registre a été faite, il devrait donc le redétecter et le remettre
    // le tab dans l'état qu'il était avant") — trouvé : validerConnexion()
    // ne vérifiait QUE le transportKey précis passé en paramètre. Si ce
    // transportKey est périmé (l'ancien transport, mort, alors que le
    // chien de garde a déjà retrouvé et reconnecté le même #série sur un
    // AUTRE transport ailleurs), cette méthode déclenchait le diagnostic
    // d'échec complet ("réessayer, redémarrer l'apk") sans jamais vérifier
    // si le registre répondait déjà ailleurs. Cette méthode comble ce
    // trou : sonde tous les transports actuellement ouverts, et pour
    // chacun (sauf celui à exclure), interroge son DeliveryController
    // déjà vivant via api_registerValidate() (déjà utilisée ailleurs dans
    // ce fichier, coût faible — GET_DELIVERY_STATUS + GET_FIELD, jamais
    // GET_MACHINE_STATUS) pour comparer le #série. Retourne la clé du
    // transport trouvé, ou null si vraiment introuvable ailleurs.
    private String findAliveTransportForSerial(String serialId, int node, String excludeTransportKey) {
        if (serialId == null || serialId.trim().isEmpty()) return null;
        try {
            java.util.List<com.pa.lcr.lcp.transport.TransportSnapshot> snaps =
                    activity.getMediaTransportManager().listSnapshots();
            if (snaps == null) return null;
            for (com.pa.lcr.lcp.transport.TransportSnapshot s : snaps) {
                if (s == null || s.key == null || s.key.equals(excludeTransportKey)) continue;
                com.pa.lcr.lcp.DeliveryController dc =
                        RegisterSessionManager.get(activity).getController(s.key, node);
                if (dc == null || dc.isStopped()) continue;
                try {
                    com.pa.lcr.lcp.ApiResult r = dc.api_registerValidate(
                            null, node > 0 ? Integer.valueOf(node) : null, null, null, null, false);
                    if (r != null && r.data != null) {
                        String foundSerial = r.data.optString("serial_id", "");
                        if (serialId.trim().equalsIgnoreCase(foundSerial.trim())) {
                            Log.i(TAG, "findAliveTransportForSerial: #série=" + serialId
                                    + " trouvé sur transport=" + s.key + " (excluait " + excludeTransportKey + ")");
                            return s.key;
                        }
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            Log.w(TAG, "findAliveTransportForSerial: erreur — " + e.getMessage());
        }
        return null;
    }

    /**
     * Valide que le registre est joignable.
     * Si non joignable → déclenche le diagnostic en background.
     *
     * @return true si le registre répond, false si diagnostic lancé
     */
    public boolean validerConnexion(String transportKey, int node, String serialId, String woNum) {
        return validerConnexion(transportKey, node, serialId, woNum,
                null, null, null, null, null);
    }

    /**
     * Surcharge portant le contexte complet du deep link.
     *
     * ✅ FIX (2026-07-29, preuve logcat 00:38) : la version à 4 arguments ne
     * pouvait STRUCTURELLEMENT pas transporter deepLinkHandler/woIdGuid/produit/
     * preset jusqu'à lancerDiagnosticForce(). Tout diagnostic parti de ce chemin
     * (surErreurConnexion → validerConnexion) arrivait donc au bloc de relance
     * finale avec deepLinkHandler == null :
     *
     *     if (deepLinkHandler != null && woNum != null && !woNum.isEmpty())
     *
     * … condition fausse, donc lancerLivraison() jamais appelé. Le diagnostic
     * réussissait, le tab passait Connected-Ready, et la livraison ne repartait
     * pas — sans dialog Continuer/Annuler, puisque ce dialog vit dans
     * DeepLinkHandler.lancerLivraison().
     *
     * Tous les paramètres de contexte sont facultatifs (null accepté) : quand ils
     * sont absents, le comportement est identique à l'ancienne version.
     */
    public boolean validerConnexion(String transportKey, int node, String serialId, String woNum,
            String woIdGuid, String produit, String presetStr, String mac,
            com.pa.lcrdemo.DeepLinkHandler deepLinkHandler) {
        // ✅ Si transportKey vide — chercher le transport BT actif automatiquement
        String tkResolu = transportKey;
        if (tkResolu == null || tkResolu.isEmpty()) {
            try {
                java.util.List<com.pa.lcr.lcp.transport.TransportSnapshot> snaps =
                    activity.getMediaTransportManager().listSnapshots();
                if (snaps != null) {
                    for (com.pa.lcr.lcp.transport.TransportSnapshot s : snaps) {
                        // ✅ Supporter BT, USB, TCP — pas de filtre par type
                        if (s.key != null && !s.key.isEmpty()) {
                            tkResolu = s.key;
                            Log.i(TAG, "validerConnexion: transport auto-détecté = " + tkResolu);
                            break;
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        final String tkFinal = tkResolu;

        // 1. Vérifier io.isOpen()
        boolean ioOk = false;
        try {
            TransportIo io = activity.getMediaTransportManager().getByKey(tkFinal);
            ioOk = (io != null && io.isOpen());
        } catch (Exception e) {
            Log.w(TAG, "isOpen check ERR: " + e.getMessage());
            try { com.pa.lcr.lcp.log.LogBus.err(node, "RegisterConnectionHelper.isOpenCheck", e); } catch (Exception ignored) {}
        }

        if (!ioOk) {
            Log.w(TAG, "validerConnexion: io mort — transport=" + tkFinal);
            // ✅ AJOUTÉ (14 août 2026) — avant de lancer le diagnostic
            // d'échec, vérifier si ce même #série répond déjà ailleurs
            // (le chien de garde a peut-être déjà reconnecté sur un autre
            // transport pendant que ce tab-ci tenait encore l'ancien).
            String transportAilleurs = findAliveTransportForSerial(serialId, node, tkFinal);
            if (transportAilleurs != null) {
                Log.i(TAG, "validerConnexion: registre déjà reconnecté ailleurs ("
                        + transportAilleurs + ") — pas un échec, mise à jour du tab au lieu du diagnostic");
                try { com.pa.lcr.lcp.log.LogBus.ui(node, "[MEDIA][CONTINUITÉ] #série=" + serialId
                        + " déjà actif sur " + transportAilleurs + " — tab redirigé au lieu d'un diagnostic d'échec"); } catch (Exception ignored) {}
                try {
                    activity.runOnUiThread(() -> {
                        try { activity.onConfigureMediaActivated(transportAilleurs, "REDIRECT_ALREADY_ALIVE"); }
                        catch (Exception ignored) {}
                    });
                } catch (Exception ignored) {}
                return true;
            }
            // ✅ CORRIGÉ (25 août 2026, demande Paul — précisé : "on garde
            // le diagnostique en affichage et réessayer fait le même
            // principe qu'après la suppression du tab") — le dialogue
            // diagnostic reste affiché (le chauffeur doit voir qu'il y a
            // un problème), mais son bouton "Réessayer" réutilise
            // maintenant removeTabAndFragment() au lieu de l'ancienne
            // boucle de 3 tentatives (confirmée trop courte par log réel).
            new Thread(() -> lancerDiagnosticForce(tkFinal, node, serialId, woNum,
                    woIdGuid, produit, presetStr, mac, deepLinkHandler)).start();
            return false;
        }

        // 2. ÉPREUVE RÉELLE du registre — pas un flag en mémoire
        //
        // ✅ FIX (2026-07-29, preuve logcat 00:04) : cette étape ne faisait
        // AUCUNE IO hors livraison. Elle lisait dc.getState() (une valeur en
        // mémoire, qui reste à CONNECTED indéfiniment sur un socket BT zombie)
        // et api_tickSnapshot() (lecture de CACHE, qui retourne toujours ok=1).
        // Le contrôle d'âge par tick_age_ms ne s'exécutait que pendant
        // RUNNING_FLOWING/RUNNING_PAUSED.
        //
        // Conséquence observée : validerTransportEtRegistrePuis détectait
        // correctement la déconnexion avec une VRAIE commande
        //   "-> ÉCHEC (err=ERR_LCP_CONNECT_FAILED msg=Validate: 0 - LCP error.)"
        // puis appelait surErreurConnexion → validerConnexion, qui répondait
        //   "validerConnexion: OK"
        // et annulait le verdict. Aucun diagnostic n'était lancé, le bouton
        // Status ne produisait aucune réaction. Un point de décision fort
        // était écrasé par un point de décision faible en aval.
        //
        // On envoie maintenant la MÊME commande réelle que
        // validerTransportEtRegistrePuis — api_registerValidate() — liée au
        // node et au serial précis. Les deux points de décision utilisent
        // désormais le même critère et ne peuvent plus se contredire.
        boolean tickOk = false;
        try {
            com.pa.lcr.lcp.DeliveryController dc =
                RegisterSessionManager.get(activity).getController(tkFinal, node);
            if (dc == null) {
                Log.w(TAG, "validerConnexion: controller null pour transport=" + tkFinal);
            } else if (dc.isStopped()) {
                // Controller arrêté = executor Terminated = incapable d'exécuter
                // quoi que ce soit d'asynchrone. Inutile de le sonder.
                Log.w(TAG, "validerConnexion: controller STOPPED (executor Terminated) — transport=" + tkFinal);
            } else {
                com.pa.lcr.lcp.ApiResult r = dc.api_registerValidate(
                        null,
                        node > 0 ? Integer.valueOf(node) : null,
                        (serialId != null && !serialId.isEmpty()) ? serialId : null,
                        null, null, false);

                // Seul ERR_LCP_CONNECT_FAILED indique une vraie panne de
                // communication. Les autres échecs (ticket en attente, livraison
                // active, mauvais serial) sont des états MÉTIER normaux — le
                // registre a répondu, donc la connexion est bonne. Même critère
                // que validerTransportEtRegistrePuis, volontairement.
                boolean vraieDeconnexion = (r != null) && (r.code != 1)
                        && com.pa.lcr.lcp.RegisterValidator.Codes.ERR_LCP_CONNECT_FAILED.equals(r.err);
                tickOk = (r != null) && !vraieDeconnexion;

                Log.i(TAG, "validerConnexion: registerValidate code="
                        + (r != null ? String.valueOf(r.code) : "null")
                        + " err=" + (r != null ? r.err : "-")
                        + " msg=" + (r != null ? r.msg : "-")
                        + " -> tickOk=" + tickOk);
            }
        } catch (Exception e) {
            // Une exception ici est elle-même un signal de panne — on ne
            // l'avale pas en concluant OK.
            Log.w(TAG, "validerConnexion: registerValidate EXCEPTION: " + e.getMessage());
            try { com.pa.lcr.lcp.log.LogBus.err(node, "RegisterConnectionHelper.validerConnexion", e); } catch (Exception ignored) {}
            tickOk = false;
        }

        if (!tickOk) {
            Log.w(TAG, "validerConnexion: registre ne répond pas — transport=" + tkFinal);
            // ✅ AJOUTÉ (14 août 2026) — même vérification que la branche
            // "io mort" ci-dessus : avant de conclure à un vrai échec,
            // vérifier si ce #série répond déjà ailleurs.
            String transportAilleurs2 = findAliveTransportForSerial(serialId, node, tkFinal);
            if (transportAilleurs2 != null) {
                Log.i(TAG, "validerConnexion: registre déjà reconnecté ailleurs ("
                        + transportAilleurs2 + ") — pas un échec, mise à jour du tab au lieu du diagnostic");
                try { com.pa.lcr.lcp.log.LogBus.ui(node, "[MEDIA][CONTINUITÉ] #série=" + serialId
                        + " déjà actif sur " + transportAilleurs2 + " — tab redirigé au lieu d'un diagnostic d'échec"); } catch (Exception ignored) {}
                try {
                    activity.runOnUiThread(() -> {
                        try { activity.onConfigureMediaActivated(transportAilleurs2, "REDIRECT_ALREADY_ALIVE"); }
                        catch (Exception ignored) {}
                    });
                } catch (Exception ignored) {}
                return true;
            }
            // ✅ CORRIGÉ (25 août 2026, demande Paul) — même correctif que
            // la branche "io mort" ci-dessus : le dialogue reste affiché,
            // mais son bouton "Réessayer" fait maintenant le même principe
            // qu'une suppression manuelle de tab (voir plus bas).
            new Thread(() -> lancerDiagnosticForce(tkFinal, node, serialId, woNum,
                    woIdGuid, produit, presetStr, mac, deepLinkHandler)).start();
            return false;
        }

        Log.i(TAG, "validerConnexion: OK — transport=" + tkFinal + " node=" + node);
        return true;
    }

    // =========================================================
    // Diagnostic en background — 4 étapes avec dialog progressif
    // =========================================================

    /**
     * Prend le verrou de diagnostic, ou refuse si un diagnostic est déjà actif.
     *
     * Un seul diagnostic à la fois : ses étapes 1 à 3 ferment des sockets et
     * réinitialisent le BT, donc deux instances concurrentes se sabotent
     * mutuellement (voir la note en haut du fichier).
     *
     * @return true si le verrou est pris (l'appelant DOIT appeler
     *         libererLeVerrouDiagnostic() dans un finally), false si refusé.
     */
    private static synchronized boolean prendreLeVerrouDiagnostic(String origine) {
        long now = System.currentTimeMillis();
        if (diagnosticEnCours) {
            long age = now - diagnosticStartMs;
            if (age < DIAGNOSTIC_STALE_MS) {
                Log.w(TAG, origine + ": diagnostic déjà en cours depuis " + age
                        + "ms — REFUSÉ (on laisse le premier terminer)");
                return false;
            }
            Log.w(TAG, origine + ": diagnostic précédent bloqué depuis " + age
                    + "ms (> " + DIAGNOSTIC_STALE_MS + "ms) — reprise du verrou");
        }
        diagnosticEnCours = true;
        diagnosticStartMs = now;
        Log.i(TAG, origine + ": verrou diagnostic pris");
        return true;
    }

    // ✅ AJOUTÉ (21 oct 2026) — horodatage du dernier diagnostic ayant réussi (lcpOk). Le deep link s'en sert pour
    // savoir si le diagnostic a pris en charge la reprise de la livraison (preuve DB 21 oct 08:22 : diagnostic
    // en ÉCHEC, registre connecté plus tard par l'onglet, deep link parti sans relancer la livraison).
    private static volatile long diagnosticSuccesMs = 0L;
    public static long getDiagnosticSuccesMs() { return diagnosticSuccesMs; }

    /** ✅ AJOUTÉ (20 oct 2026) — vrai si un diagnostic est en cours (verrou non périmé). */
    public static boolean isDiagnosticEnCours() {
        return diagnosticEnCours && (System.currentTimeMillis() - diagnosticStartMs) < DIAGNOSTIC_STALE_MS;
    }

    private static synchronized void libererLeVerrouDiagnostic() {
        diagnosticEnCours = false;
        diagnosticStartMs = 0L;
        Log.i(TAG, "verrou diagnostic libéré");
    }

    private void lancerDiagnostic(String transportKey, int node, String serialId, String woNum) {
        if (!prendreLeVerrouDiagnostic("lancerDiagnostic")) return;
        new Thread(() -> {
            try {
                diagnostic(transportKey, node, serialId, woNum);
            } finally {
                libererLeVerrouDiagnostic();
            }
        }).start();
    }

    /**
     * Lance le diagnostic avec reprise d'un verrou COINCÉ uniquement.
     *
     * ⚠️ Le nom "Force" est historique : depuis 2026-07-29, cette méthode ne
     * force PLUS par-dessus un diagnostic réellement actif — elle ne reprend le
     * verrou que si le précédent dépasse DIAGNOSTIC_STALE_MS. Deux diagnostics
     * simultanés se ferment mutuellement les sockets (voir note en haut du
     * fichier).
     *
     * Utilisé après oneshot/start orchestration error — le registre ne répond pas
     * même si BT est connecté (câble série débranché par exemple).
     */
    public void lancerDiagnosticForce(String transportKey, int node, String serialId, String woNum) {
        lancerDiagnosticForce(transportKey, node, serialId, woNum, null, null, null, null, null);
    }

    /**
     * Surcharge avec paramètres complets du deep link.
     * Après succès du diagnostic, relance automatiquement la livraison.
     * Compatible Android 9-15 — pas d'API version-spécifique.
     */
    public void lancerDiagnosticForce(String transportKey, int node, String serialId,
            String woNum, String woIdGuid, String produit, String presetStr,
            String mac, com.pa.lcrdemo.DeepLinkHandler deepLinkHandler) {
        if (!prendreLeVerrouDiagnostic("lancerDiagnosticForce")) return;
        try {
            diagnostic(transportKey, node, serialId, woNum,
                woIdGuid, produit, presetStr, mac, deepLinkHandler);
        } finally {
            libererLeVerrouDiagnostic();
        }
    }

    /** ✅ AJOUTÉ (7 août 2026, demande Paul — "bouton cancel sur l'écran
     *  diagnostique les phases un à 3") — fermeture propre du dialogue et
     *  log clair quand l'utilisateur annule entre deux étapes. Ne relance
     *  rien — l'utilisateur devra redéclencher le diagnostic manuellement
     *  s'il le souhaite. Le verrou diagnostic est déjà libéré par le
     *  finally de l'appelant (lancerDiagnosticForce) — rien à faire ici. */
    private void fermerDialogueAnnule(android.app.AlertDialog[] dlg) {
        Log.w(TAG, "Diagnostic interrompu par annulation utilisateur");
        try {
            activity.runOnUiThread(() -> {
                if (dlg[0] != null && dlg[0].isShowing()) dlg[0].dismiss();
                try { android.widget.Toast.makeText(activity, "Diagnostic annulé", android.widget.Toast.LENGTH_SHORT).show(); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }

    private void diagnostic(String transportKey, int node, String serialId, String woNum) {
        diagnostic(transportKey, node, serialId, woNum, null, null, null, null, null);
    }

    private void diagnostic(String transportKey, int node, String serialId, String woNum,
            String woIdGuid, String produit, String presetStr,
            String mac, com.pa.lcrdemo.DeepLinkHandler deepLinkHandler) {
        // Lire contexte depuis LcrDeliveryStatusDb
        String ticketNo = "";
        String fSerialId = (serialId != null && !serialId.isEmpty()) ? serialId : "";
        int fNode = node;
        try {
            // ✅ CORRIGÉ (9 sept 2026, demande Paul — vrai leak confirmé
            // par logcat : "SQLiteConnection object for database
            // ...lcr_delivery.db was leaked!" répété plusieurs fois de
            // suite) — trouvé, avec certitude, après un audit systématique
            // des 71 instanciations de connexions BD dans tout le projet :
            // ce chemin précis (diagnostic(), appelé à chaque diagnostic
            // manuel) était le SEUL des 71 à ne jamais fermer sa
            // connexion — jamais de finally, jamais de close(). Corrigé
            // avec le même patron try/finally déjà utilisé partout
            // ailleurs dans le projet.
            LcrDeliveryStatusDb db = new LcrDeliveryStatusDb(activity);
            try {
                LcrDeliveryStatusDb.DeliveryRow row = (woNum != null && !woNum.isEmpty())
                    ? db.getLatestForWo(woNum) : db.getLastDelivery();
                if (row != null) {
                    if (row.ticketNo != null) ticketNo = row.ticketNo;
                    if (fSerialId.isEmpty() && row.serialId != null && !row.serialId.isEmpty())
                        fSerialId = row.serialId;
                    if (fNode <= 0 && row.lcrnode > 0) fNode = row.lcrnode;
                }
            } finally {
                try { db.close(); } catch (Exception ignoredClose) {}
            }
        } catch (Exception e) {
            Log.w(TAG, "DB read ERR: " + e.getMessage());
            try { com.pa.lcr.lcp.log.LogBus.err(node, "RegisterConnectionHelper.dbRead", e); } catch (Exception ignored) {}
        }

        final String fTicketNo = ticketNo;
        final String fSerialIdFinal = fSerialId;
        final int fNodeFinal = fNode;
        final String[] etapes = new String[4];
        final boolean[] etapesOk = new boolean[4];
        final String[] erreurDetail = {""};

        // Dialog progressif
        // ✅ FIX (7 août 2026, demande Paul — "un bouton cancel sur l'écran
        // diagnostique les phases un à 3") — avant ce fix, setCancelable(false)
        // sans aucun bouton, impossible d'interrompre un diagnostic en cours
        // même si l'utilisateur voulait reprendre le contrôle manuellement.
        // Le drapeau est vérifié au DÉBUT de chaque étape (1, 2, 3) — une
        // étape déjà en vol (ex. un Thread.sleep() ou un appel LCP bloquant)
        // continue jusqu'à sa fin naturelle, mais la SUIVANTE ne démarre pas.
        final boolean[] annule = {false};
        final android.app.AlertDialog.Builder dlgBuilder =
            new android.app.AlertDialog.Builder(activity);
        dlgBuilder.setCancelable(false);
        dlgBuilder.setNegativeButton("Annuler", (d, w) -> {
            annule[0] = true;
            Log.w(TAG, "Diagnostic annulé par l'utilisateur");
        });
        // Habillage moderne (12 nov 2026) — DiagnosticUi : mêmes données, présentation seulement.
        final DiagnosticUi.Progression prog = new DiagnosticUi.Progression(activity);
        dlgBuilder.setView(prog.racine());
        final android.app.AlertDialog[] dlg = {null};
        final Object dlgLock = new Object();
        activity.runOnUiThread(() -> quandChauffeurLibre(() -> {
            // Diagnostic déjà terminé pendant l'attente d'une réponse du chauffeur : rien à afficher.
            if (!diagnosticEnCours || annule[0] || activity.isFinishing() || activity.isDestroyed()) {
                synchronized (dlgLock) { dlgLock.notifyAll(); }
                return;
            }
            dlg[0] = dlgBuilder.show();
            DiagnosticUi.styler(dlg[0]);
            enregistrerDialogueDiag(dlg[0]);
            synchronized (dlgLock) { dlgLock.notifyAll(); }
        }));
        synchronized (dlgLock) {
            try { if (dlg[0] == null) dlgLock.wait(2000); } catch (Exception ignored) {}
        }

        Runnable updateDlg = () -> activity.runOnUiThread(() -> {
            if (dlg[0] == null || !dlg[0].isShowing()) return;
            prog.maj(etapes, etapesOk, !erreurDetail[0].isEmpty() ? getPremierEchec(etapesOk) : -1);
        });

        // ✅ AJOUTÉ (10 nov 2026, demande Paul — "après deux minutes à se connecter au registre qui tourne encore en
        // boucle, il faut supprimer le tab; ça restaure la session en cours; ça arrive si on perd la connexion") —
        // chien de garde : si CE diagnostic tourne encore après DIAGNOSTIC_BOUCLE_MS, on l'arrête (les étapes suivantes
        // ne démarrent pas), on ferme l'écran et on supprime le tab comme une suppression manuelle. La détection
        // passive recrée alors le tab et reprend la session. Sans effet si le registre est déjà joignable.
        final long departDiag = diagnosticStartMs;
        final String serieGarde = fSerialIdFinal;
        final int nodeGarde = fNodeFinal;
        new Thread(() -> {
            try {
                long limite = System.currentTimeMillis() + DIAGNOSTIC_BOUCLE_MS;
                while (System.currentTimeMillis() < limite) {
                    Thread.sleep(1000);
                    if (annule[0] || !diagnosticEnCours || diagnosticStartMs != departDiag) return;
                }
                if (annule[0] || !diagnosticEnCours || diagnosticStartMs != departDiag) return;
                if (serieGarde == null || serieGarde.isEmpty()) return;
                if (findAliveTransportForSerial(serieGarde, nodeGarde, null) != null) return;
                annule[0] = true;
                RESET_AUTO_MS.put(serieGarde + "#" + nodeGarde, System.currentTimeMillis());
                try { com.pa.lcr.lcp.log.LogBus.ui(nodeGarde, "[RESET-AUTO] Connexion toujours en cours après "
                        + (DIAGNOSTIC_BOUCLE_MS / 1000) + " s — suppression du tab, la session sera restaurée"); } catch (Exception ignored) {}
                activity.runOnUiThread(() -> {
                    try { if (dlg[0] != null && dlg[0].isShowing()) dlg[0].dismiss(); } catch (Exception ignored) {}
                    try { activity.removeTabBySerial(serieGarde, nodeGarde, "Reset auto (connexion en boucle > 2 min)"); }
                    catch (Exception ignored) {}
                });
            } catch (InterruptedException ignored) {
            } catch (Exception eGarde) {
                Log.w(TAG, "Chien de garde diagnostic ERR (non-bloquant): " + eGarde.getMessage());
            }
        }, "diag-chien-de-garde").start();

        // ✅ AJOUTÉ (21 déc 2026, demande Paul — export Support du 21 déc. 10:18 : « Queued timeout last=0x26 » puis
        // « Transport not open ») — le diagnostic partait (CONNEXION-LONGUE > 6 s) pendant que la séquence d'initialisation
        // (INIT 1/7…7/7) et le scan des produits (SCAN-AUTO) utilisaient déjà le lien. Leurs requêtes en file (rc=0x26)
        // faisaient paraître le lien « mort » à la sonde de findAliveTransportForSerial() ci-dessous, donc l'étape 1
        // (fermeture BT) et BT-RESET le coupaient sous leurs pieds. On attend ici la fin de l'initialisation de CE registre
        // (30 s au plus, annulable) AVANT d'évaluer les gardes suivantes : le lien est alors calme et la sonde juste.
        try {
            final long debutAttenteInit = System.currentTimeMillis();
            boolean attenteLoguee = false;
            while (initEnCoursPourRegistre(fSerialIdFinal, fNodeFinal)
                    && System.currentTimeMillis() - debutAttenteInit < ATTENTE_INIT_AVANT_DIAG_MS
                    && !annule[0]) {
                if (!attenteLoguee) {
                    attenteLoguee = true;
                    try { com.pa.lcr.lcp.log.LogBus.api(fNodeFinal, "[DIAG-ATTENTE] initialisation du registre en cours — le diagnostic attend"
                            + " (pas de fermeture BT ni de BT-RESET pendant INIT/SCAN, " + (ATTENTE_INIT_AVANT_DIAG_MS / 1000) + " s au plus)"); } catch (Exception ignoredLb) {}
                }
                Thread.sleep(300);
            }
            if (attenteLoguee) {
                boolean encore = initEnCoursPourRegistre(fSerialIdFinal, fNodeFinal);
                try { com.pa.lcr.lcp.log.LogBus.api(fNodeFinal, "[DIAG-ATTENTE] "
                        + (encore ? "initialisation toujours en cours après " + (ATTENTE_INIT_AVANT_DIAG_MS / 1000) + " s — le diagnostic continue"
                                  : "initialisation terminée après " + ((System.currentTimeMillis() - debutAttenteInit) / 1000) + " s — le diagnostic continue")); } catch (Exception ignoredLb) {}
            }
        } catch (InterruptedException ieAttente) {
            Thread.currentThread().interrupt();
        } catch (Exception ignoredAttente) {}

        // ✅ Vérifier si livraison active avant de déconnecter
        boolean livraisonActive = false;
        try {
            com.pa.lcr.lcp.RegisterSessionManager rsmCheck =
                com.pa.lcr.lcp.RegisterSessionManager.get(activity);
            com.pa.lcr.lcp.DeliveryController dcCheck = rsmCheck.resolveOrCreateForNode(fNodeFinal, 255);
            if (dcCheck != null) {
                com.pa.lcr.lcp.DeliveryState st = dcCheck.getState();
                livraisonActive = (st == com.pa.lcr.lcp.DeliveryState.RUNNING_FLOWING
                    || st == com.pa.lcr.lcp.DeliveryState.RUNNING_PAUSED
                    || st == com.pa.lcr.lcp.DeliveryState.ENDING);
                if (livraisonActive) Log.i(TAG, "Livraison active (" + st + ") — étapes 1 et 2 ignorées");
            }
        } catch (Exception ignored) {}

        // ✅ AJOUTÉ (19 nov 2026, demande Paul — logs 18:45:29 : un diagnostic a fait « BT-RESET » (fermeture des sockets +
        // attente 4 s) sur un lien DÉJÀ rétabli par la relance du deeplink, en pleine initialisation → « Transport not open »,
        // deuxième déconnexion, armement jamais atteint). Si le registre répond déjà (sonde #série sur un transport vivant),
        // on traite comme « rien à réinitialiser » : étapes 1-2 et fermeture des sockets zombis ignorées.
        boolean lienDejaSain = false;
        try {
            if (!livraisonActive && findAliveTransportForSerial(fSerialIdFinal, fNodeFinal, null) != null) {
                lienDejaSain = true;
                livraisonActive = true; // réutilise la garde existante (étapes 1-2 + zombis)
                try { com.pa.lcr.lcp.log.LogBus.api(fNodeFinal, "[BT-RESET] ignoré — le registre répond déjà sur un lien vivant (#série="
                    + fSerialIdFinal + ") : pas de fermeture de sockets pendant la relance"); } catch (Exception ignoredLb) {}
            }
        } catch (Exception ignored) {}
        final boolean lienDejaSainF = lienDejaSain;

        // ✅ FIX (4 août 2026, demande Paul — "la recherche du registre selon
        // son média ne fonctionne pas avec diagnostic... il ne cherche pas
        // selon son média") — trouvé : les étapes 1-2 faisaient un reset BT
        // complet (déconnexion + bt.disable()/enable(), ~3.5s) de façon
        // INCONDITIONNELLE, peu importe si le registre visé est sur USB, BT
        // ou TCP. Le deep link appelle TOUJOURS lancerDiagnosticForce("", ...)
        // avec un transportKey VIDE — donc Diagnostic n'avait de toute façon
        // aucune info sur le média réel et traitait systématiquement ça comme
        // un problème BT par défaut, gaspillant ~3.5s de reset BT inutile
        // avant même d'essayer USB (qui est pourtant la priorité #1 depuis le
        // fix d'ordre). Ici : on vérifie si un périphérique USB est
        // physiquement présent AVANT de faire quoi que ce soit — si oui, les
        // étapes 1-2 (spécifiques BT) sont sautées entièrement, on va
        // directement à l'étape 3 (recherche unifiée USB→BT→TCP).
        boolean usbDevicePresent = false;
        try {
            android.hardware.usb.UsbManager um =
                (android.hardware.usb.UsbManager) activity.getSystemService(android.content.Context.USB_SERVICE);
            if (um != null) {
                java.util.Map<String, android.hardware.usb.UsbDevice> devs = um.getDeviceList();
                usbDevicePresent = (devs != null && !devs.isEmpty());
            }
        } catch (Exception ignored) {}
        if (usbDevicePresent) {
            Log.i(TAG, "Diagnostic: périphérique USB physiquement présent — étapes 1-2 (reset BT) sautées, direct à l'étape 3");
        }

        // ÉTAPE 1 — Fermeture connexion existante
        if (annule[0]) { fermerDialogueAnnule(dlg); return; }
        // ✅ FIX (10 août 2026, demande Paul — "je vois toujours que le USB
        // est ignoré, ça fait peur") — formulation corrigée : c'est un
        // comportement NORMAL et VOULU (les étapes spécifiques au BT n'ont
        // pas de sens quand USB est déjà branché), mais "ignorée" sonnait
        // comme un problème plutôt qu'un simple saut logique attendu.
        etapes[0] = (livraisonActive || usbDevicePresent) ? "Fermeture connexion — non nécessaire ("
                + (lienDejaSainF ? "registre déjà joignable" : livraisonActive ? "livraison active" : "USB déjà branché, étape BT non applicable") + ")" : "Fermeture connexion existante";
        updateDlg.run();
        if (!livraisonActive && !usbDevicePresent) {
            try { activity.btDisconnect(); Thread.sleep(800); } catch (Exception ignored) {}
        }
        etapesOk[0] = true;
        updateDlg.run();

        // ÉTAPE 2 — Réinitialisation Bluetooth
        if (annule[0]) { fermerDialogueAnnule(dlg); return; }
        etapes[1] = (livraisonActive || usbDevicePresent) ? "Réinitialisation BT — non nécessaire ("
                + (lienDejaSainF ? "registre déjà joignable" : livraisonActive ? "livraison active" : "USB déjà branché, étape BT non applicable") + ")" : "Réinitialisation Bluetooth";
        updateDlg.run();
        if (!livraisonActive && !usbDevicePresent) {
            try {
                android.bluetooth.BluetoothAdapter bt = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
                if (bt != null && bt.isEnabled()) {
                    // bt.disable()/enable() déprécié Android 13, bloqué Android 14+
                    // Android 9-12 (API 28-32) : reset BT via disable/enable
                    // Android 13+  (API 33+)   : skip — l'OS gère le BT différemment
                    if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) {
                        bt.disable(); Thread.sleep(1500);
                        bt.enable();  Thread.sleep(2000);
                    } else {
                        // ✅ FIX (11 nov 2026, demande Paul — tablettes Android 16) — l'appli ne peut plus couper/rallumer
                        // l'adaptateur BT (bt.disable()/enable() sans effet dès Android 13). « Redémarrage » logiciel :
                        // tous les sockets BT de l'appli sont fermés (étape 1 + étape 3), puis on laisse au module BT
                        // du registre le temps de libérer l'ancien lien RFCOMM avant de rouvrir (une reconnexion trop
                        // rapide produit « read failed » / timeouts, vu le 11 nov 11:10).
                        try { bt.cancelDiscovery(); } catch (Exception ignoredCd) {}
                        try { com.pa.lcr.lcp.log.LogBus.api(fNodeFinal, "[BT-RESET] redémarrage logiciel du lien BT (Android "
                            + android.os.Build.VERSION.SDK_INT + " : adaptateur non redémarrable par l'appli) — attente 4 s"); } catch (Exception ignoredLb) {}
                        Thread.sleep(4000);
                    }
                }
            } catch (Exception ignored) {}
        }
        etapesOk[1] = true;
        updateDlg.run();

        // ÉTAPE 3 — Scan médias via api_registerConnectAuto
        // 1. connect-auto → trouve le bon média (BT/USB)
        // 2. Si trouvé → upsertRegisterTabFromScan → tab rafraîchi avec état registre
        boolean btConnecte = false;
        com.pa.lcr.lcp.DeliveryController dcFinal = null;
        // ✅ FIX : capturer la transportKey trouvée à l'étape 3 pour la relance finale —
        // l'ancien code passait toujours "" à lancerLivraison(), qui ne peut alors
        // jamais matcher le transport dans sa boucle d'attente READY (10s pour rien,
        // puis MEDIA_NOT_READY sans jamais tenter le oneshot).
        final String[] transportKeyFinal = {""};

        com.pa.lcr.lcp.MultiRegisterApiFacadeImpl facade =
            new com.pa.lcr.lcp.MultiRegisterApiFacadeImpl(activity);

        final String[] verdictPerte = {""};
        final String[][] serieAutre = {null};
        for (int attempt = 1; attempt <= 3 && !btConnecte; attempt++) {
            if (annule[0]) { fermerDialogueAnnule(dlg); return; }
            etapes[2] = "Recherche registre... (" + attempt + "/3)";
            updateDlg.run();

            // ✅ Fermer les sockets BT zombis SEULEMENT à la 1ère tentative,
            // et SEULEMENT si USB n'est pas physiquement présent (voir fix
            // plus haut — inutile et potentiellement nuisible de toucher au
            // BT quand le registre visé est sur USB).
            // ✅ CORRIGÉ (13 nov 2026, demande Paul — coupure volontaire du BT pendant le flux :
            // le journal montrait « [MEDIA][DÉCONNEXION] … diag cleanup » à 15:28:58, puis
            // « state=null — abandon du suivi ») — cette fermeture des sockets BT n'avait pas la
            // garde `livraisonActive` des étapes 1 et 2 : un diagnostic parti d'une erreur de
            // connexion (surErreurConnexion → validerConnexion) fermait donc le lien en pleine
            // livraison. Règle Paul : aucune action automatique sur le lien pendant une livraison.
            if (attempt == 1 && !usbDevicePresent && !livraisonActive) {
                try {
                    com.pa.lcr.lcp.transport.MediaTransportManager mtmClose =
                        activity.getMediaTransportManager();
                    for (com.pa.lcr.lcp.transport.TransportSnapshot s : mtmClose.listSnapshots()) {
                        if (s == null || s.key == null || !s.key.startsWith("BT:")) continue;
                        com.pa.lcr.lcp.transport.TransportIo ioClose = mtmClose.getByKey(s.key);
                        if (ioClose != null) {
                            try { ioClose.close(); } catch (Exception ignored) {}
                            Log.i(TAG, "étape 3: socket fermé " + s.key);
                        }
                        String btMacLocal = s.key.substring(3);
                        try { mtmClose.onBtDisconnected(btMacLocal, "diag cleanup"); } catch (Exception ignored) {}
                    }
                    activity.btDisconnect();
                    Thread.sleep(2000);
                } catch (Exception ignored) {}
            }

            // ✅ FIX (4 août 2026, demande Paul — "un seul endroit pour
            // initier la connexion") — l'ancienne étape 2 forçait BT à
            // s'ouvrir AVANT même d'essayer l'étape 3, alors que
            // api_registerConnectAuto() (étape 3) gère maintenant lui-même
            // USB→BT→TCP dans le bon ordre, avec verrou unique. Si le
            // registre est en fait sur USB (le cas réel le plus courant),
            // cette étape forçait un échec inutile avant même d'essayer.
            // Retirée — l'étape 3 gère tout, un seul chemin, plus de
            // duplication.

            // ✅ Étape 3: api_registerConnectAuto — probe LCP (USB→BT→TCP), valide node + serial
            Log.i(TAG, "étape 3: api_registerConnectAuto tentative " + attempt
                + " node=" + fNodeFinal + " serial=" + fSerialIdFinal);
            // ✅ 14 oct 2026 (demande Paul) : diagnostic lancé par un deep link avec btmac →
            // la recherche se limite à cette MAC (mac = null pour tout autre appelant).
            com.pa.lcr.lcp.ApiResult r = facade.api_registerConnectAuto(
                fSerialIdFinal.isEmpty() ? null : fSerialIdFinal, fNodeFinal,
                (mac != null && !mac.trim().isEmpty()) ? mac.trim() : null);
            Log.i(TAG, "étape 3: code=" + r.code + " msg=" + r.msg);

            // ✅ FIX (4 août 2026, demande Paul — "je veux le détail complet
            // de chaque tentative de connexion sur chaque transport") —
            // affiche maintenant, ligne par ligne, ce qui a été tenté sur
            // CHAQUE transport (USB/BT/TCP), pas juste "Recherche... (1/3)".
            try {
                org.json.JSONArray details = (r.data != null) ? r.data.optJSONArray("attemptsDetail") : null;
                if (details != null && details.length() > 0) {
                    StringBuilder sbDetail = new StringBuilder();
                    for (int di = 0; di < details.length(); di++) {
                        org.json.JSONObject a = details.optJSONObject(di);
                        if (a == null) continue;
                        sbDetail.append("  • ").append(a.optString("media", "?"))
                            .append(" (").append(a.optString("transportKey", "?")).append(") — ")
                            .append(a.optString("outcome", "?")).append("\n");
                    }
                    Log.i(TAG, "étape 3: détail par transport:\n" + sbDetail);
                    etapes[2] = "Recherche registre... (" + attempt + "/3)\n" + sbDetail.toString().trim();
                    updateDlg.run();
                }
            } catch (Exception ignored) {}

            if (r.code == 1) {
                String foundKey    = r.data != null ? r.data.optString("transportKey", "") : "";
                String foundSerial = r.data != null ? r.data.optString("serial", fSerialIdFinal) : fSerialIdFinal;
                Log.i(TAG, "étape 3: TROUVÉ ✓ transport=" + foundKey + " serial=" + foundSerial);
                final String fKey    = foundKey;
                final String fSerial = foundSerial;
                transportKeyFinal[0] = foundKey;
                activity.runOnUiThread(() -> {
                    if (!fKey.isEmpty()) {
                        // ✅ Détection isLc3 centralisée — même mécanisme partagé
                        // (voir MainActivity.resolveIsLc3), plus de logique dupliquée.
                        activity.upsertRegisterTabFromScan(fKey, fNodeFinal, 255, fSerial, true,
                                activity.resolveIsLc3(fKey, fNodeFinal));
                    }
                    activity.refreshAllTabsMediaStatus();
                });
                try { Thread.sleep(500); } catch (Exception ignored) {}
                etapes[2] = "✅ Registre trouvé — " + foundKey.replace("BT:", "BT: ") + " | Serial: " + foundSerial;
                updateDlg.run();

                // ✅ CORRIGÉ (25 août 2026, demande Paul — "le diagnostique ne
                // fonctionne pas... pourquoi le diagnostic ne suit pas le
                // même chemin que la détection") — trouvé, exactement le
                // même bug que celui corrigé plus tôt aujourd'hui dans le
                // refresh de migration : getController() ne fait que LIRE
                // une session déjà existante. L'hypothèse du 4 août
                // (api_registerConnectAuto() aurait déjà tout créé) ne tient
                // pas toujours en pratique — confirmé par "Controller non
                // disponible" à l'étape 4, alors que l'étape 3 vient de
                // confirmer que le registre a bien été trouvé. getOrCreate()
                // est sûr à appeler même si une session existe déjà
                // (retourne simplement l'existante) — plus de dépendance
                // fragile sur le timing d'un autre appel.
                com.pa.lcr.lcp.transport.TransportIo ioPourDiag = null;
                try { ioPourDiag = activity.getMediaTransportManager().getByKey(fKey); } catch (Exception ignored) {}
                if (ioPourDiag != null) {
                    dcFinal = com.pa.lcr.lcp.RegisterSessionManager.get(activity)
                        .getOrCreate(fKey, fNodeFinal, 255, ioPourDiag);
                } else {
                    dcFinal = com.pa.lcr.lcp.RegisterSessionManager.get(activity)
                        .getController(fKey, fNodeFinal);
                }

                btConnecte = true;
                etapesOk[2] = true;
            } else {
                erreurDetail[0] = r.msg;
                // ✅ AJOUTÉ (11 nov 2026, demande Paul) — verdict à chaque tentative : le lien BT existe-t-il
                // (RFCOMM ouvert mais le registre ne répond pas) ou le BT lui-même est-il inaccessible ?
                verdictPerte[0] = classerPerte(r);
                serieAutre[0] = serieDifferente(r);
                try { com.pa.lcr.lcp.log.LogBus.api(fNodeFinal, "[PERTE-CONNEXION] tentative " + attempt + "/3 échouée — "
                    + libelleVerdict(verdictPerte[0])); } catch (Exception ignoredLb) {}
                if (attempt < 3) try { Thread.sleep(2000); } catch (Exception ignored) {}
            }
        }
        updateDlg.run();

        if (!btConnecte) {
            // Après 3 tentatives : la connexion est véritablement perdue — écrit dans Support avec la cause.
            try { com.pa.lcr.lcp.log.LogBus.api(fNodeFinal, "[PERTE-CONNEXION] connexion véritablement perdue après 3 tentatives — "
                + libelleVerdict(verdictPerte[0])
                + ("BT_INACCESSIBLE".equals(verdictPerte[0])
                    ? " → le Bluetooth est fautif : redémarrage logiciel du lien tenté ; si ça persiste, le chauffeur doit désactiver puis réactiver le Bluetooth (panneau rapide) et ouvrir l'écran Support"
                    : " → le Bluetooth est présent, c'est le registre qui ne répond pas (alimentation / mode communication / autre appareil connecté)")); } catch (Exception ignoredLb) {}
            causeAffichee = causeChauffeur(verdictPerte[0], serieAutre[0]);
            afficherEchec(dlg[0], etapes, etapesOk,
                "Registre non trouvé\n"
                + "Cause probable : " + libelleVerdict(verdictPerte[0]) + "\n"
                + "⚡ Assurez-vous que :\n• Le Bluetooth est activé\n• Le registre est sous tension\n• Le registre est en mode communication BT",
                woNum, fTicketNo, fNodeFinal, fSerialIdFinal,
                woIdGuid, produit, presetStr, mac, deepLinkHandler);
            return;
        }

        // ÉTAPE 4 — Vérification état registre
        etapes[3] = "Vérification registre LCR...";
        updateDlg.run();
        boolean lcpOk = false;
        try {
            if (dcFinal != null) {
                com.pa.lcr.lcp.DeliveryState st = dcFinal.getState();
                // ✅ CORRIGÉ (25 août 2026) — même bug que REGISTRE/PRODUIT
                // corrigés plus tôt aujourd'hui : IDLE manquait ici aussi.
                lcpOk = (st == com.pa.lcr.lcp.DeliveryState.CONNECTED
                    || st == com.pa.lcr.lcp.DeliveryState.IDLE
                    || st == com.pa.lcr.lcp.DeliveryState.RUNNING_FLOWING
                    || st == com.pa.lcr.lcp.DeliveryState.RUNNING_PAUSED
                    || st == com.pa.lcr.lcp.DeliveryState.ENDING);
                if (!lcpOk) {
                    try { dcFinal.requestLiveSample(); } catch (Exception ignored) {}
                    for (int w = 0; w < 30; w++) {
                        try { Thread.sleep(300); } catch (Exception ignored) {}
                        st = dcFinal.getState();
                        if (st == com.pa.lcr.lcp.DeliveryState.CONNECTED
                            || st == com.pa.lcr.lcp.DeliveryState.IDLE
                            || st == com.pa.lcr.lcp.DeliveryState.RUNNING_FLOWING
                            || st == com.pa.lcr.lcp.DeliveryState.RUNNING_PAUSED) {
                            lcpOk = true; break;
                        }
                    }
                    if (!lcpOk) erreurDetail[0] = "État: " + dcFinal.getState();
                }
                Log.i(TAG, "étape 4: state=" + dcFinal.getState() + " lcpOk=" + lcpOk);
            } else {
                erreurDetail[0] = "Controller non disponible";
            }
        } catch (Exception e) {
            erreurDetail[0] = e.getMessage() != null ? e.getMessage() : "Timeout LCP";
        }
        etapesOk[3] = lcpOk;
        updateDlg.run();

        if (!lcpOk) {
            causeAffichee = causeChauffeur("REGISTRE_MUET", null);
            afficherEchec(dlg[0], etapes, etapesOk,
                "BT connecté mais registre LCR ne répond pas\n" + erreurDetail[0] + "\n\n"
                + "⚡ Assurez-vous que :\n• L'alimentation du registre est branchée\n• Le registre est en mode communication\n• Aucun autre appareil n'est connecté",
                woNum, fTicketNo, fNodeFinal, fSerialIdFinal,
                woIdGuid, produit, presetStr, mac, deepLinkHandler);
            return;
        }

        // Succès — fermer dialog et basculer vers le tab
        diagnosticSuccesMs = System.currentTimeMillis();
        Log.i(TAG, "diagnostic: registre joignable — node=" + fNodeFinal + " serial=" + fSerialIdFinal);
        activity.runOnUiThread(() -> {
            // ✅ CORRIGÉ (9 sept 2026, demande Paul — vrai FATAL EXCEPTION
            // confirmé par logcat, tuant tout le processus : "View=...
            // MainActivity not attached to window manager" sur
            // Dialog.dismiss()) — trouvé, avec certitude : ce dismiss()
            // ne vérifiait que dlg[0] != null, jamais si l'Activity était
            // encore vivante/attachée à une fenêtre. Si l'Activity se
            // fait détruire (Quit, navigation, tuée en arrière-plan)
            // pendant que ce diagnostic tournait encore, ce callback
            // différé tentait de fermer un dialogue dont la fenêtre
            // n'existait plus — crash complet de l'app, pas juste ce
            // dialogue. Vérifie maintenant l'état réel avant d'agir, avec
            // un filet try/catch en plus par précaution.
            if (activity.isFinishing() || activity.isDestroyed()) return;
            if (dlg[0] != null && dlg[0].isShowing()) {
                try { dlg[0].dismiss(); } catch (Exception ignoredDismiss) {}
            }
            try { activity.showPage(0); } catch (Exception ignored) {}
        });

        // ✅ FIX : ne PAS appeler resolveOrCreateForNode()/getOrCreate() (synchronized,
        // même moniteur pour toute la classe) depuis le thread UI. Si un autre thread
        // (check périodique STATUS_B du tab, réattachement étape 3) est en train de
        // faire un probe LCP bloquant (opGetField jusqu'à 3000ms) en tenant ce verrou,
        // le thread UI se gelait en silence — sans exception, sans log — et la relance
        // de la livraison n'avait jamais lieu.
        // (11-12 nov 2026, demande Paul — « je ne veux rien briser sur le processus de livraison ») : aucune reprise
        // automatique depuis la base. Seul le contexte transmis par le deep link (ou le bouton vert « Lancer livraison »)
        // peut relancer une livraison ; une livraison déjà active sur le registre se rétablit via requestStatus() plus bas.
        String woNumX = woNum, woIdX = woIdGuid, produitX = produit, presetX = presetStr, macX = mac;
        com.pa.lcrdemo.DeepLinkHandler dlhX = deepLinkHandler;
        final String woNumR = woNumX, woIdR = woIdX, produitR = produitX, presetR = presetX, macR = macX;
        final com.pa.lcrdemo.DeepLinkHandler dlhR = dlhX;
        new Thread(() -> {
            try { Thread.sleep(1500); } catch (Exception ignored) {}
            try {
                com.pa.lcr.lcp.DeliveryController dc2 =
                    com.pa.lcr.lcp.RegisterSessionManager.get(activity)
                        .resolveOrCreateForNode(fNodeFinal, 255);
                if (dc2 != null) {
                    dc2.requestStatus();
                    dc2.requestLiveSample();

                    // ✅ AJOUTÉ (28 août 2026, demande Paul — "s'il y avait
                    // une livraison en cours il ferait quoi, le tab nous
                    // ramènerait automatiquement à running_flowing") —
                    // trouvé : le "dejaLivre" plus bas ne vérifie QUE
                    // l'historique BD (une livraison déjà TERMINÉE) —
                    // aveugle à une livraison RÉELLEMENT EN COURS
                    // maintenant (qui n'a pas encore de ligne en BD,
                    // puisqu'elle n'est pas terminée). Une vraie lecture
                    // synchrone du registre, ici, AVANT toute décision de
                    // relance : si une livraison coule vraiment en ce
                    // moment, requestStatus()/requestLiveSample()
                    // ci-dessus suffisent déjà à ramener l'état à
                    // RUNNING_FLOWING naturellement — aucun besoin
                    // d'appeler lancerLivraison(), qui pourrait montrer le
                    // dialogue "bon déjà complété" ou même réarmer une
                    // livraison, alors qu'une vraie est déjà en cours.
                    if (dc2.api_isDeliveryActiveNow()) {
                        Log.i(TAG, "diagnostic succès — livraison RÉELLEMENT active sur le registre (deliveryActive=1) — "
                            + "aucune relance automatique, l'état RUNNING_FLOWING se rétablit déjà via requestStatus/requestLiveSample ci-dessus");
                        return;
                    }
                }
            } catch (Exception ignored) {}

            // ✅ Relancer la livraison automatiquement si paramètres deep link disponibles
            // ✅ FIX (5 août 2026, demande Paul — "valider si le ticket_number a
            // une quantité net/gross, l'idée est de ne pas avoir de multiples
            // livraisons") — avant de relancer automatiquement, vérifier si la
            // DERNIÈRE livraison enregistrée pour ce WO a déjà du net/gross
            // non-nul. Si oui, une vraie livraison a déjà eu lieu — relancer
            // créerait une livraison EN PLUS, pas une reprise légitime d'une
            // tentative qui n'avait jamais vraiment démarré. On ne relance
            // automatiquement QUE si la dernière tentative était vide (0L),
            // signe qu'elle n'avait jamais réellement livré quoi que ce soit.
            boolean dejaLivre = false;
            try {
                LcrDeliveryStatusDb dbCheck = new LcrDeliveryStatusDb(activity);
                try {
                    LcrDeliveryStatusDb.DeliveryRow last = (woNumR != null && !woNumR.isEmpty())
                        ? dbCheck.getLatestForWo(woNumR) : null;
                    if (last != null && (last.netL > 0.0 || last.grossL > 0.0)) {
                        dejaLivre = true;
                        Log.w(TAG, "diagnostic succès — relance auto ANNULÉE : dernière livraison pour "
                            + woNumR + " a déjà net=" + last.netL + " gross=" + last.grossL
                            + " (ticket=" + last.ticketNo + ") — pas de relance pour éviter une livraison en plus");
                    }
                } finally {
                    try { dbCheck.close(); } catch (Exception ignored) {}
                }
            } catch (Exception e) {
                Log.w(TAG, "diagnostic succès — check net/gross avant relance ERR: " + e.getMessage());
                try { com.pa.lcr.lcp.log.LogBus.err(node, "RegisterConnectionHelper.checkNetGrossAvantRelance", e); } catch (Exception ignored) {}
            }

            if (!dejaLivre && dlhR != null && woNumR != null && !woNumR.isEmpty()) {
                Log.i(TAG, "diagnostic succès — relance livraison auto woNum=" + woNumR
                    + " transportKey=" + transportKeyFinal[0]);
                dlhR.lancerLivraison(
                    transportKeyFinal[0],
                    fNodeFinal,
                    fSerialIdFinal,
                    woNumR,
                    woIdR != null ? woIdR : "",
                    produitR != null ? produitR : "",
                    presetR != null ? presetR : "",
                    macR != null ? macR : "",
                    true // skipConnexionCheck — diagnostic étape 4 vient de confirmer lcpOk=true
                );
            }
        }).start();
    }

    // =========================================================
    // Utilitaires
    // =========================================================

    /** Verdict à partir du détail par transport : REGISTRE_MUET (RFCOMM ouvert, aucune réponse LCP),
     *  BT_INACCESSIBLE (impossible d'ouvrir le lien BT), ou INCONNU. */
    private static String classerPerte(com.pa.lcr.lcp.ApiResult r) {
        try {
            org.json.JSONArray d = (r != null && r.data != null) ? r.data.optJSONArray("attemptsDetail") : null;
            boolean muet = false, inaccessible = false;
            if (d != null) {
                for (int i = 0; i < d.length(); i++) {
                    org.json.JSONObject a = d.optJSONObject(i);
                    if (a == null) continue;
                    String o = a.optString("outcome", "");
                    if (o.contains("série illisible")) muet = true;
                    else if (o.contains("connexion à la MAC cible impossible") || o.contains("transport fermé")) inaccessible = true;
                }
            }
            if (muet) return "REGISTRE_MUET";
            if (inaccessible) return "BT_INACCESSIBLE";
        } catch (Exception ignored) {}
        return "INCONNU";
    }

    /** Si un registre a répondu mais avec un autre #série que celui attendu : retourne {trouvé, attendu}, sinon null. */
    private static String[] serieDifferente(com.pa.lcr.lcp.ApiResult r) {
        try {
            org.json.JSONArray d = (r != null && r.data != null) ? r.data.optJSONArray("attemptsDetail") : null;
            if (d == null) return null;
            java.util.regex.Pattern pat = java.util.regex.Pattern.compile("#série trouvé \\(([^)]*)\\) ne correspond pas à celui attendu \\(([^)]*)\\)");
            for (int i = 0; i < d.length(); i++) {
                org.json.JSONObject a = d.optJSONObject(i);
                if (a == null) continue;
                java.util.regex.Matcher m = pat.matcher(a.optString("outcome", ""));
                if (m.find()) return new String[]{m.group(1), m.group(2)};
            }
        } catch (Exception ignored) {}
        return null;
    }

    /** Message court, en mots du chauffeur, de la CAUSE trouvée par le diagnostic (affiché sur la carte de la flamme). */
    private static String causeChauffeur(String verdict, String[] serie) {
        if (serie != null) return "Mauvais registre : le registre joint (série " + serie[0]
            + ") n’est pas celui du bon de travail (série " + serie[1] + "). Branchez ou appairez le bon registre, puis touchez Reconnecter.";
        if ("REGISTRE_MUET".equals(verdict)) return "Le Bluetooth fonctionne, mais le registre ne répond pas. Vérifiez qu’il est sous tension "
            + "et qu’aucun autre appareil n’y est connecté, puis touchez Reconnecter.";
        if ("BT_INACCESSIBLE".equals(verdict)) return "Le registre n’est pas connecté au Bluetooth. Activez le Bluetooth de la tablette "
            + "(coupez-le puis rallumez-le), vérifiez que le registre est sous tension, puis touchez Reconnecter.";
        return "Aucun registre trouvé. Vérifiez l’alimentation du registre et le Bluetooth, puis touchez Reconnecter.";
    }

    private volatile String causeAffichee = "";

    private static String libelleVerdict(String v) {
        if ("REGISTRE_MUET".equals(v)) return "BT présent mais le registre ne répond pas";
        if ("BT_INACCESSIBLE".equals(v)) return "BT inaccessible (lien Bluetooth impossible à ouvrir)";
        return "cause indéterminée";
    }

    private int getPremierEchec(boolean[] etapesOk) {
        for (int i = 0; i < etapesOk.length; i++) {
            if (!etapesOk[i]) return i;
        }
        return etapesOk.length - 1;
    }

    /** Dernier reset automatique du tab, par « serial#node » (évite de supprimer le tab en boucle). */
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> RESET_AUTO_MS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final long RESET_AUTO_MIN_MS = 3 * 60 * 1000L;
    /** Durée max d'un diagnostic de connexion avant suppression automatique du tab. */
    private static final long DIAGNOSTIC_BOUCLE_MS = 2 * 60 * 1000L;

    /** Attente maximale de la fin de runInitSequence() avant que le diagnostic touche au lien BT (21 déc 2026). */
    private static final long ATTENTE_INIT_AVANT_DIAG_MS = 30_000L;

    /**
     * Vrai si la séquence d'initialisation (runInitSequence) ou le scan des produits de CE registre tourne. Le registre est
     * reconnu par son node et, si les deux sont connus, par son #série ; un onglet sans arguments n'est pas retenu.
     */
    private boolean initEnCoursPourRegistre(String serialId, int node) {
        try {
            for (androidx.fragment.app.Fragment f : activity.getSupportFragmentManager().getFragments()) {
                if (!(f instanceof RegisterTabFragment)) continue;
                RegisterTabFragment tab = (RegisterTabFragment) f;
                if (!tab.initSequenceRunning.get()) continue;
                android.os.Bundle a = tab.getArguments();
                if (a == null || a.getInt("node", -1) != node) continue;
                String sTab = a.getString("serial", "");
                if (serialId != null && !serialId.isEmpty() && sTab != null && !sTab.isEmpty()
                        && !sTab.equals(serialId)) continue;
                return true;
            }
        } catch (Exception ignored) {}
        // ✅ AJOUTÉ (21 déc 2026, export Support 11:35 — le diagnostic a attendu 3 s puis fermé le lien à 11:31:07 alors que
        // le scan des produits tournait encore : INIT passe à l'étape suivante après 5 s même si le scan n'est pas fini, donc
        // initSequenceRunning retombe à false AVANT la fin du scan). DeliveryController.scanInProgress est posé pendant
        // tout lancerScanProduits() (et retiré dans son finally) : on l'attend aussi.
        try {
            com.pa.lcr.lcp.DeliveryController dc =
                    com.pa.lcr.lcp.RegisterSessionManager.get(activity).resolveOrCreateForNode(node, 255);
            if (dc != null && dc.scanInProgress) return true;
        } catch (Exception ignored) {}
        return false;
    }

    private void afficherEchec(
            android.app.AlertDialog dlgPrev,
            String[] etapes, boolean[] etapesOk,
            String erreur, String woNum, String ticketNo,
            int node, String serialId,
            String woIdGuid, String produit, String presetStr, String mac,
            com.pa.lcrdemo.DeepLinkHandler deepLinkHandler) {

        activity.runOnUiThread(() -> {
            if (dlgPrev != null && dlgPrev.isShowing()) dlgPrev.dismiss();

            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 4; i++) {
                if (etapes[i] == null) break;
                sb.append(etapesOk[i] ? "✅" : "❌")
                  .append(" Étape ").append(i+1).append("/4 — ").append(etapes[i]).append("\n");
            }
            sb.append("\n⛔ ").append(erreur);
            // ✅ 10 nov 2026 (demande Paul) — l'écran n'affiche plus WO / Ticket / Node / Serial ni « Contactez le
            // support » : tout s'arrête à la dernière consigne. Le courriel et le support gardent le résumé complet.
            final String resumeAffiche = sb.toString();
            if (woNum == null || woNum.isEmpty()) {
                sb.append("\n\nℹ️ Aucun bon de travail actif\nLivraison manuelle — aucun WO associé");
            } else {
                sb.append("\n\nWO: ").append(woNum);
                sb.append(" | Ticket: ").append(ticketNo != null && !ticketNo.isEmpty() ? ticketNo : "—");
            }
            sb.append("\nNode: ").append(node).append(" | Serial: ").append(serialId);
            sb.append("\n\nContactez le support :\n").append(SUPPORT_EMAIL);

            final String resumeComplet = sb.toString();
            final String sujet = "[Filgo-Sonic] Registre non joignable — "
                + (woNum != null && !woNum.isEmpty() ? "WO:" + woNum : "Livraison manuelle");
            final String corps = resumeComplet + "\n\nTimestamp: " + new java.util.Date();

            // Registre déjà revenu CONNECTED : l'écran d'échec n'a plus de raison d'être.
            if (CONNECTE_DEPUIS.containsKey(node)) {
                try { com.pa.lcr.lcp.log.LogBus.api(node, "[DIAGNOSTIC] écran d'échec non affiché — registre déjà connecté"); } catch (Exception ignored) {}
                return;
            }
            // ✅ AJOUTÉ (10 nov 2026, demande Paul — "si la connexion au registre tourne en boucle, il faut
            // supprimer le tab et le repartir") — même geste que « Réessayer » / suppression manuelle du tab, mais
            // automatique : une fois par registre et par RESET_AUTO_MIN_MS, seulement si le registre n'est joignable
            // sur aucun transport. Si l'échec persiste, la suite (flamme / écran d'échec) s'affiche normalement.
            try {
                final String cleReset = (serialId == null ? "" : serialId) + "#" + node;
                final long maintenant = System.currentTimeMillis();
                Long dernier = RESET_AUTO_MS.get(cleReset);
                if (serialId != null && !serialId.isEmpty()
                        && (dernier == null || maintenant - dernier > RESET_AUTO_MIN_MS)
                        && findAliveTransportForSerial(serialId, node, null) == null) {
                    RESET_AUTO_MS.put(cleReset, maintenant);
                    try { com.pa.lcr.lcp.log.LogBus.ui(node, "[RESET-AUTO] Échec de reconnexion — suppression du tab "
                            + "et redémarrage de la détection (serial=" + serialId + ")"); } catch (Exception ignored) {}
                    activity.removeTabBySerial(serialId, node, "Reset auto (échec de reconnexion) — même principe que suppression manuelle");
                }
            } catch (Exception eReset) {
                Log.w(TAG, "Reset auto ERR (non-bloquant): " + eReset.getMessage());
            }
            // ✅ AJOUTÉ (10 nov 2026, demande Paul) — mode simplifié : l'écran d'échec ne reste plus ouvert. La flamme
            // cogne (tic tic) et sa carte donne la consigne N1 ou « Ouvrir un ticket » ; le dernier résultat du
            // diagnostic est joint à la demande de support. Mode Admin : l'écran d'échec habituel.
            try {
                if (SimplifiedDriverOverlay.signalerEchecDiagnostic(resumeComplet, causeAffichee)) {
                    try { com.pa.lcr.lcp.log.LogBus.api(node, "[DIAGNOSTIC] écran d'échec remplacé par l'alerte de la flamme (support)"); } catch (Exception ignored) {}
                    return;
                }
            } catch (Exception e) {
                Log.w(TAG, "alerte flamme non posée (écran d'échec habituel): " + e.getMessage());
            }
            final android.app.AlertDialog.Builder dlgEchecB = new android.app.AlertDialog.Builder(activity)
                .setView(DiagnosticUi.vueEchec(activity, etapes, etapesOk, erreur))
                .setCancelable(true)
                .setPositiveButton("Réessayer", (d, w) -> {
                    d.dismiss();
                    // ✅ CORRIGÉ (25 août 2026, demande Paul — "on corrige
                    // l'écran diagnostique... réessayer fait le même
                    // principe qu'après la suppression du tab") — d'abord
                    // vérifie si déjà reconnecté ailleurs (comme avant);
                    // sinon, au lieu de l'ancienne boucle interne
                    // (lancerDiagnosticForce, confirmée trop courte par
                    // log réel — 54s observés pour une vraie reconnexion
                    // BT), délègue à removeTabBySerial() — même
                    // comportement qu'une suppression manuelle de tab,
                    // qui laisse la détection passive (déjà fiable)
                    // reprendre le relais.
                    new Thread(() -> {
                        String transportDejaVivant = findAliveTransportForSerial(serialId, node, null);
                        if (transportDejaVivant != null) {
                            Log.i(TAG, "Réessayer: registre déjà joignable sur " + transportDejaVivant
                                    + " — diagnostic sauté, fermeture seule");
                            try { com.pa.lcr.lcp.log.LogBus.ui(node, "[RETRY] Déjà reconnecté sur "
                                    + transportDejaVivant + " — diagnostic sauté"); } catch (Exception ignored) {}
                            activity.runOnUiThread(() -> {
                                try {
                                    android.widget.Toast.makeText(activity, "✅ Registre déjà reconnecté",
                                            android.widget.Toast.LENGTH_SHORT).show();
                                } catch (Exception ignored) {}
                            });
                            return;
                        }
                        Log.i(TAG, "Réessayer: pas déjà vivant — suppression du tab "
                                + "(même principe qu'une suppression manuelle) pour serial=" + serialId + " node=" + node);
                        try { com.pa.lcr.lcp.log.LogBus.ui(node, "[RETRY] Suppression du tab — "
                                + "détection passive prend le relais (comme une suppression manuelle)"); } catch (Exception ignored) {}
                        activity.runOnUiThread(() -> {
                            try { activity.removeTabBySerial(serialId, node, "Réessayer (diagnostic) — même principe que suppression manuelle"); }
                            catch (Exception ignored) {}
                        });
                    }).start();
                })
                .setNeutralButton("Redémarrer l’app", (d, w) -> {
                    try {
                        android.content.Intent intent = activity.getPackageManager()
                            .getLaunchIntentForPackage(activity.getPackageName());
                        if (intent != null) {
                            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                                | android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                            activity.startActivity(intent);
                        }
                        android.os.Process.killProcess(android.os.Process.myPid());
                    } catch (Exception e) {
                        Log.e(TAG, "Restart ERR: " + e.getMessage());
                        try { com.pa.lcr.lcp.log.LogBus.err(node, "RegisterConnectionHelper.restart", e); } catch (Exception ignored) {}
                    }
                });
            quandChauffeurLibre(() -> {
                if (CONNECTE_DEPUIS.containsKey(node) || activity.isFinishing() || activity.isDestroyed()) return;
                android.app.AlertDialog dEchec = dlgEchecB.show();
                DiagnosticUi.styler(dEchec);
                enregistrerDialogueDiag(dEchec);
            });
        });
    }

    public static boolean estErreurConnexion(Exception e) {
        if (e == null) return false;
        if (e instanceof java.io.IOException) return true;
        String msg = e.getMessage() != null ? e.getMessage().toLowerCase() : "";
        return msg.contains("timeout")
            || msg.contains("socket")
            || msg.contains("broken pipe")
            || msg.contains("connection")
            || msg.contains("transport")
            || msg.contains("bt")
            || msg.contains("lcp")
            || msg.contains("io error");
    }
}