package com.pa.lcrdemo;

// ═══════════════════════════════════════════════════════════════
// COMPATIBILITÉ ANDROID : API 28 (Android 9) → API 35 (Android 15)
// Tester sur Android 9 (192.168.134.105) ET Android 15 (R52X508K2DR)
// ═══════════════════════════════════════════════════════════════

import com.pa.lcr.lcp.transport.TransportIo;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.widget.NestedScrollView;
import androidx.fragment.app.Fragment;

import com.pa.lcr.lcp.*;
import com.pa.lcr.lcp.log.LogBus;
import com.pa.lcr.lcp.transport.MediaTransportManager;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class RegisterTabFragment extends Fragment {

    private static final String ARG_NODE = "node";
    private static final String ARG_FROM = "from";
    private static final String ARG_SERIAL = "serial";
    private static final String ARG_TRANSPORT = "transport";

    public static RegisterTabFragment newInstance(int node, int from) {
        RegisterTabFragment f = new RegisterTabFragment();
        Bundle b = new Bundle();
        b.putInt(ARG_NODE, node);
        b.putInt(ARG_FROM, from);
        f.setArguments(b);
        return f;
    }

    public void onTabActivated() {
        // ✅ CORRIGÉ (2 sept 2026, demande Paul — "le processus de
        // livraison n'a jamais été respecté pour ça... le tab est resté
        // sur 145, mais en arrière c'était 146") — trouvé : mon propre
        // correctif précédent bloquait TOUT onTabActivated() dès son
        // entrée, y compris connectThisRegister() (la SEULE méthode qui
        // attache le vrai controller, et donc les listeners en direct
        // onLiveQty/onLiveStatus) — l'écran restait figé sur l'ancienne
        // livraison pendant que la nouvelle armait et se terminait
        // entièrement en arrière-plan, invisible. La vraie protection
        // contre la course ne doit bloquer QUE runInitSequence() (la
        // vraie source du problème original), pas connectThisRegister()
        // ni le reste — déplacée plus bas, juste devant runInitSequence().
        // ✅ REMPLACÉ (13 août 2026, demande Paul — "on fait les sections")
        // — l'ancienne cascade de postDelayed (runStatusBLikeButton à 300ms,
        // checkPendingDeliveryForThisRegister à 600ms, autoScanProduitsSiNecessaire
        // à 3000ms) tirait sur le registre à des moments différents, sans
        // ordre garanti ni dépendance entre eux. Remplacée par runInitSequence()
        // — une seule cascade séquentielle, chaque section attend la
        // précédente. Ancien code laissé plus bas en commentaire, pas
        // supprimé, au cas où il faille revenir en arrière rapidement.
        //
        // ✅ CORRIGÉ (26 août 2026, demande Paul — "où est le scan de
        // produit") — trouvé LE vrai bug racine, confirmé par mesure de
        // temps réelle (chaque tentative de runInitSequence échouait en
        // ~500ms, la durée d'UNE seule pause de section, jamais les 6) :
        // connectThisRegister() — la SEULE méthode qui assigne une vraie
        // valeur à `controller` — n'était JAMAIS appelée par
        // onTabActivated(). Le refactor du 13 août vers runInitSequence()
        // a emporté cet appel critique avec l'ancienne cascade, sans que
        // personne s'en aperçoive. controller restait donc null pour
        // toujours sur une activation automatique de tab — REGISTRE
        // échouait systématiquement dès sa première vérification, avant
        // même d'avoir eu la chance de se connecter pour de vrai.
        // ✅ ÉLARGI (26 août 2026, demande Paul — "je marque qu'il y a un
        // lag dans le tick... si je fais NEW, il n'est pas nécessaire de
        // repasser l'activation du tab") — trouvé : le garde ne protégeait
        // que runInitSequence(), pas connectThisRegister() lui-même — celle-
        // ci a bien SA PROPRE garde interne (12 août), mais elle s'exécute
        // quand même à chaque appel avant de vérifier et abandonner. Ce
        // n'est pas gratuit — juste vérifier l'état de retour coûte du
        // temps réel sur le lien LCP partagé avec le tick. Le garde
        // vérifie maintenant l'état AVANT même d'appeler
        // connectThisRegister(), pour qu'une réactivation redondante
        // pendant une livraison active (déclenchée par
        // showRegisterFragmentByKey(), peu importe la source exacte) ne
        // touche RIEN du tout au lien LCP.
        // ✅ SIMPLIFIÉ (26 août 2026) — réutilise etatLivraisonActiveDetecte(),
        // définie une seule fois, plutôt que de répéter la même liste
        // d'états à chaque garde.
        if (etatLivraisonActiveDetecte("onTabActivated (avant connectThisRegister)")) {
            LogBus.api(node, "[INIT] onTabActivated sauté au complet — livraison active");
            return;
        }
        connectThisRegister(false);
        // ✅ AJOUTÉ (26 août 2026, demande Paul — "je ne suis pas supposé
        // avoir quoi que ce soit qui roule en arrière-plan sur une
        // livraison avec RUNNING_FLOWING") — trouvé : runInitSequence()
        // n'avait AUCUN garde empêchant tout le cycle (incluant le scan
        // complet des 16 produits, une opération de plusieurs secondes) de
        // repartir pendant une livraison active. Si onTabActivated() se
        // redéclenche en RUNNING_FLOWING (mise en arrière-plan/premier
        // plan de l'app pendant une vraie livraison), toute la séquence
        // repartait — en concurrence directe avec le tick en direct pour
        // le même lien LCP, causant exactement le lag décrit. Même liste
        // d'états que la garde déjà existante dans connectThisRegister()
        // (12 août 2026) — une livraison active n'a besoin d'aucune
        // re-vérification registre/produit/preset, elle est déjà en cours.
        // Second passage, après connectThisRegister() — au cas où l'état
        // aurait changé entretemps (ex: PRESTART venait de démarrer).
        // ✅ SIMPLIFIÉ (26 août 2026) — même méthode centralisée.
        if (etatLivraisonActiveDetecte("onTabActivated (avant runInitSequence)")
                || armementEnCoursParCetteSession) {
            LogBus.api(node, "[INIT] runInitSequence sauté — livraison active ou armement en cours par cette session");
            return;
        }
        runInitSequence();

        /* ANCIEN CODE (13 août 2026) — désactivé, conservé pour rollback rapide :
        ui.postDelayed(() -> {
            try { runStatusBLikeButton("TAB_ACTIVATED"); } catch (Exception ignored) {}
        }, 300);
        ui.postDelayed(() -> checkPendingDeliveryForThisRegister(), 600);
        autoScanArmedForThisActivation = true;
        ui.postDelayed(() -> {
            if (autoScanArmedForThisActivation && controller != null
                    && controller.getState() == DeliveryState.CONNECTED) {
                autoScanArmedForThisActivation = false;
                autoScanProduitsSiNecessaire();
            }
        }, 3000);
        */
    }

    /**
     * Vérifie si ActiveDeliveryStore a une livraison PENDING pour ce registre.
     * Si serial + node correspondent → valider + afficher infos + bouton Lancer.
     */
    private volatile long lastCheckPendingMs = 0;
    // ✅ AJOUTÉ (13 août 2026, demande Paul — "juste une fois est suffisant
    // si on revient avec l'information") — même principe que
    // lastCheckPendingMs ci-dessus, pour rechercherWoDepuisRegistre().
    private volatile long lastWoLookupMs = 0;

    /**
     * ✅ AJOUTÉ (11 nov 2026, demande Paul — « je veux rester dans Filgo-Registre et faire le bouton vert Lancer
     * livraison avec les mêmes infos que le deep link ; l'interface est déjà là, je reconnecte le registre et je fais la
     * suite ») — appelé quand le registre repasse CONNECTED sans nouveau deep link : on relit la livraison en attente
     * (ActiveDeliveryStore) et on réaffiche le bouton vert « 🚀 Lancer la livraison » (WO, produit, preset d'origine).
     * Rien n'est lancé tout seul : c'est le chauffeur qui appuie.
     */
    public void surRegistreReconnecte() {
        try {
            if (!isAdded()) return;
            ui.postDelayed(() -> {
                try {
                    if (!isAdded()) return;
                    lastCheckPendingMs = 0L;     // contourne l'anti-rebond : c'est un vrai changement d'état
                    LogBus.api(node, "[LANCER-LIVRAISON] registre reconnecté — relecture de la livraison en attente (bouton vert)");
                    checkPendingDeliveryForThisRegister();
                } catch (Exception ignored) {}
            }, 1200);
        } catch (Exception ignored) {}
    }

    private void checkPendingDeliveryForThisRegister() {
        try {
            android.content.Context ctx = getContext();
            if (ctx == null) return;

            // ✅ FIX CRITIQUE (11 août 2026, demande Paul — "j'ai un lag
            // vraiment énorme dans le tab... le live ne suivait pas
            // pentoute") — trouvé via logcat : cette méthode se
            // reprogramme elle-même toutes les 1.5s (voir
            // onTabMediaStatusChanged, ligne ~1966) — INDÉFINIMENT, dès
            // qu'un changement de média se produit UNE SEULE fois. L'ancien
            // anti-rebond (1500ms) ne protégeait rien puisque la fenêtre de
            // reprogrammation correspond EXACTEMENT à la fenêtre de
            // throttle — chaque cycle passait à travers. Résultat :
            // getOrCreate() martelé en boucle même pendant une livraison
            // RUNNING_FLOWING active, en compétition directe avec le vrai
            // sondage live pour le même verrou partagé. Corrigé : sauté
            // complètement pendant une livraison active.
            if (controller != null) {
                com.pa.lcr.lcp.DeliveryState stCourant = controller.getState();
                if (stCourant == com.pa.lcr.lcp.DeliveryState.RUNNING_FLOWING
                        || stCourant == com.pa.lcr.lcp.DeliveryState.RUNNING_PAUSED) {
                    return;
                }
            }

            // ✅ FIX lag : cette méthode est appelée 3 fois en rafale (600/800/1500ms)
            // à chaque retour dans le tab (onTabActivated + onResume x2), chacune
            // refaisant ActiveDeliveryStore.load() sur le thread UI. Anti-rebond pour
            // n'exécuter le travail réel qu'une fois par courte fenêtre.
            long now = System.currentTimeMillis();
            if (now - lastCheckPendingMs < 1500) return;
            lastCheckPendingMs = now;

            com.pa.lcr.lcp.storage.ActiveDeliveryStore ads =
                new com.pa.lcr.lcp.storage.ActiveDeliveryStore(ctx);
            com.pa.lcr.lcp.storage.ActiveDeliveryStore.ActiveDelivery ad = ads.load();

            // ✅ AJOUTÉ (13 oct 2026, demande Paul) — un job "STARTED" qui est en fait une
            // ligne orpheline (remplacée par une livraison plus récente de ce registre)
            // ne doit plus déclencher de reprise ni détourner un nouveau deep link :
            // marquée ORPHELIN (voir LcrDeliveryStatusDb.marquerOrphelines), puis
            // ActiveDeliveryStore relu (vidé si c'était ce job).
            if (ad != null && "STARTED".equals(ad.status) && ad.jobId != null && !ad.jobId.isEmpty()
                    && serialFromArgs != null && !serialFromArgs.isEmpty()) {
                try {
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbOrphAd =
                        new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(ctx);
                    try {
                        if (dbOrphAd.marquerOrphelines(ctx, serialFromArgs) > 0) ad = ads.load();
                    } finally {
                        try { dbOrphAd.close(); } catch (Exception ignored) {}
                    }
                } catch (Exception eOrphAd) {
                    android.util.Log.w("RegisterTabFragment", "marquerOrphelines (ActiveDelivery STARTED) ERR (non-bloquant): " + eOrphAd.getMessage());
                }
            }

            // ✅ Filet de sécurité — capturer le contexte WO stable dès qu'on le voit,
            // et rafraîchir le panneau cumulatif. Ceci doit tourner MÊME si le
            // controller est CONNECTED (l'état normal une fois le registre lié) —
            // c'est une opération de lecture seule, elle n'interfère avec rien.
            // ✅ FIX : ce bloc tournait avant APRÈS le garde d'état plus bas, qui
            // incluait CONNECTED dans sa liste d'états à ignorer — bloquant donc
            // systématiquement ce rafraîchissement dès que le registre était bien
            // connecté, exactement le moment où on en a besoin.
            if (ad != null && ad.woNum != null && !ad.woNum.isEmpty()) {
                currentWoNum = ad.woNum;
                if (ad.woIdGuid != null && !ad.woIdGuid.isEmpty()) currentWoIdGuid = ad.woIdGuid;
                poserGuidsFs(ad.woNum, ad.stopid, ad.productid);
                rafraichirCumulWo();
            }

            // ✅ Si le controller est déjà en livraison active — ne pas interférer
            // avec la suite de cette méthode (proposer de reprendre une livraison
            // PENDING). CONNECTED retiré de cette liste — voir commentaire ci-dessus.
            if (controller != null) {
                com.pa.lcr.lcp.DeliveryState st = controller.getState();
                if (st == com.pa.lcr.lcp.DeliveryState.RUNNING_FLOWING
                        || st == com.pa.lcr.lcp.DeliveryState.RUNNING_PAUSED
                        || st == com.pa.lcr.lcp.DeliveryState.ENDING) return;
            }

            if (ad == null || (!"PENDING".equals(ad.status) && !"CANCELLED".equals(ad.status) && !"STARTED".equals(ad.status))) return;

            // ✅ AJOUTÉ (8 sept 2026, demande Paul — "récupérer le coup")
            // — trouvé, confirmé par code : un armement réussi
            // (status=STARTED, jobId valide) dont le suivi s'est fait
            // rejeter silencieusement (Activity recréée pendant l'appel,
            // voir safeExecute()) attendait ici un clic MANUEL sur
            // "🚀 Lancer la livraison" — rien ne le relançait tout seul.
            // Reprend maintenant automatiquement, dès qu'on revoit ce tab
            // — le vrai CMD_RUN part sans que le chauffeur ait à faire
            // quoi que ce soit.
            // ✅ CORRIGÉ (25 sept 2026, demande Paul — "je ne dois en
            // aucun cas démarrer une nouvelle livraison car elle n'a pas
            // été demandé... il faut que le tab puisse reconnaître que
            // ce n'est pas un deeplink qui l'appelle") — cette relance
            // se déclenchait pour TOUT retour dans le tab (y compris un
            // simple basculement via le sélecteur de tâches Android,
            // sans aucun nouvel Intent) dès qu'un job restait à
            // status=STARTED — peu importe depuis quand. Ne relance
            // maintenant QUE si un vrai deep link vient tout juste
            // d'arriver (drapeau à usage unique, jamais posé par un
            // simple onResume()) — sinon, le contexte reste affiché
            // sans jamais démarrer quoi que ce soit tout seul.
            boolean cetAppelVientDunDeepLink = venantDunVraiDeepLink;
            venantDunVraiDeepLink = false; // consommé, usage unique
            if ("STARTED".equals(ad.status) && ad.jobId != null && !ad.jobId.isEmpty()) {
                if (!cetAppelVientDunDeepLink) {
                    LogBus.api(node, "[REPRISE-AUTO] job coincé (status=STARTED) détecté mais SAUTÉ — ce retour dans le tab ne vient pas d'un deep link (ex. sélecteur de tâches Android), jamais relancé sans demande explicite");
                } else {
                    MainActivity mainReprise = (MainActivity) getActivity();
                    if (mainReprise != null && mainReprise.getDeepLinkHandler() != null
                            && !mainReprise.getDeepLinkHandler().isPollActif(ad.jobId)) {
                        LogBus.api(node, "[REPRISE-AUTO] job coincé détecté (status=STARTED) — relance jobId=" + ad.jobId);
                        mainReprise.getDeepLinkHandler().reprendreLivraisonEnAttente(
                            ad.jobId, node, ad.woNum, currentWoIdGuid, serialFromArgs,
                            ad.mac != null ? ad.mac : "");
                    }
                }
            }

            // ✅ Si CANCELLED — remettre net/gross à zéro (nouvelle livraison à venir)
            if ("CANCELLED".equals(ad.status)) {
                ui.post(() -> {
                    if (txtQtyNet   != null) txtQtyNet.setText("NET: 0.0");
                    if (txtQtyGross != null) txtQtyGross.setText("GROSS: 0.0");
                });
                return;
            }

            if (ad.woNum == null || ad.woNum.isEmpty()) return;

            // ✅ Bon registre — effacer lastResultJson stale
            com.pa.lcrdemo.DeepLinkHandler.lastResultJson = null;

            // Forcer attachement listener UI
            ui.post(() -> connectThisRegister(false));

            // Attendre que le controller soit prêt puis afficher
            final com.pa.lcr.lcp.storage.ActiveDeliveryStore.ActiveDelivery fAd = ad;
            ui.postDelayed(() -> showDeliveryReadyPanel(fAd), 800);

        } catch (Exception e) {
            android.util.Log.w("RegisterTabFragment",
                "checkPendingDeliveryForThisRegister ERR: " + e.getMessage());
        }
    }

    /**
     * Affiche les infos de la livraison en attente et le bouton Lancer.
     * Appelé après validation serial/node.
     */
    private void showDeliveryReadyPanel(
            com.pa.lcr.lcp.storage.ActiveDeliveryStore.ActiveDelivery ad) {
        try {
            // ✅ Garde: ne pas afficher si le status est DONE (livraison déjà complétée)
            // On ne bloque plus sur le ticket affiché — trop agressif pour les nouvelles livraisons
            if ("DONE".equals(ad.status)) {
                android.util.Log.i("RegisterTabFragment",
                    "showDeliveryReadyPanel annulé — status DONE");
                return;
            }
            // ✅ AJOUTÉ (9 sept 2026, demande Paul — capture d'écran
            // montrant le bouton vert "Lancer la livraison" apparaître
            // juste avant que le vrai RUNNING_FLOWING (déclenché par un
            // deep link déjà en train de s'armer) ne prenne effet) —
            // trouvé : ce panneau se déclenche sur un délai fixe (800ms),
            // complètement indépendant du vrai runInitSequence() qui
            // tourne en parallèle. Taper sur ce bouton pendant cette
            // fenêtre reste sans danger (lancerDepuisStore() envoie un
            // vrai deep link interne, protégé par le même garde-fou
            // armementEnCoursParCetteSession qu'hier) — mais l'affichage
            // lui-même est trompeur, laissant croire qu'aucun armement
            // n'est en cours alors qu'il y en a déjà un. Sauté si un
            // armement est déjà en cours, peu importe sa source.
            if (armementEnCoursParCetteSession) {
                android.util.Log.i("RegisterTabFragment",
                    "showDeliveryReadyPanel annulé — armement déjà en cours (" + armementEnCoursSource + ")");
                return;
            }

            // ✅ Afficher infos livraison dans txtDeliveryUid
            if (txtDeliveryUid != null) {
                txtDeliveryUid.setText(
                    "WO: " + ad.woNum
                    + "  |  Produit: " + ad.produit
                    + "  |  Preset: " + (int) ad.preset + " L");
                txtDeliveryUid.setTextColor(
                    android.graphics.Color.parseColor("#15803d"));
            }

            // ✅ Remplacer le bouton Retour WO par "Lancer la livraison"
            if (btnRetourWO != null) {
                btnRetourWO.setVisibility(android.view.View.VISIBLE);
                btnRetourWO.setText("🚀 Lancer la livraison");
                btnRetourWO.setBackgroundColor(
                    android.graphics.Color.parseColor("#15803d"));

                // ✅ Lancer directement sans repasser par FSM
                final com.pa.lcr.lcp.storage.ActiveDeliveryStore.ActiveDelivery fAd = ad;
                btnRetourWO.setOnClickListener(v -> lancerDepuisStore(fAd));
            }

            android.widget.Toast.makeText(getContext(),
                "✅ Registre validé — prêt pour " + ad.woNum,
                android.widget.Toast.LENGTH_LONG).show();

        } catch (Exception e) {
            android.util.Log.w("RegisterTabFragment",
                "showDeliveryReadyPanel ERR: " + e.getMessage());
        }
    }

    /**
     * Lance la livraison directement depuis ActiveDeliveryStore — sans repasser par FSM.
     */
    private void lancerDepuisStore(
            com.pa.lcr.lcp.storage.ActiveDeliveryStore.ActiveDelivery ad) {
        try {
            // Remettre le bouton à son état normal
            if (btnRetourWO != null) {
                btnRetourWO.setText("Retour au Bon de travail");
                btnRetourWO.setBackgroundColor(
                    android.graphics.Color.parseColor("#185FA5"));
                btnRetourWO.setOnClickListener(v -> { LogBus.api(node, "[ACTION-CLIC] RETOUR_WO"); retournerAuWorkOrder(); });
            }

            // ✅ MAC pour deep link de retour
            String macToUse = ad.mac != null ? ad.mac : "";
            if (macToUse.isEmpty() && tabTransportKey != null && tabTransportKey.startsWith("BT:")) {
                macToUse = tabTransportKey.substring(3);
            }
            final String fMac = macToUse;
            final String fWoNum = ad.woNum;
            final String fWoIdGuid = ad.woIdGuid != null ? ad.woIdGuid : "";
            final String fSerialId = ad.serialId != null ? ad.serialId : "";
            final int fNode = ad.node;
            // ✅ CORRIGÉ (14 sept 2026, demande Paul — "ce bouton reprend
            // le tab et deeplink, s'il y a eu changement volontaire
            // livreur on prend en compte le changement du livreur pour
            // faire un set product et preset dans le registre avant
            // d'armer la livraison") — trouvé : cette fonction utilisait
            // TOUJOURS ad.produit/ad.preset, les valeurs figées
            // d'ActiveDeliveryStore au moment du PENDING original —
            // jamais ce que le chauffeur a pu corriger à l'écran
            // (spnProduct/edtPreset) pendant que l'erreur transport
            // bloquait l'armement. Lit maintenant l'écran en premier
            // (même lecture que le bouton local, getPendingProduct()) —
            // si le chauffeur a vraiment changé quelque chose, c'est SA
            // valeur qui repart dans le deep link interne, donc dans le
            // vrai Set Field Data (produit+preset) que api_deliveryOneShotStart()
            // fait déjà sur le registre avant d'armer. Sinon (aucun
            // changement détecté), repli sur ad.produit/ad.preset —
            // comportement inchangé pour le cas normal.
            int produitEcran = getPendingProduct();
            double presetEcran = 0.0;
            try {
                if (edtPreset != null) {
                    String txtPreset = edtPreset.getText().toString().trim();
                    if (!txtPreset.isEmpty()) presetEcran = Double.parseDouble(txtPreset);
                }
            } catch (Exception ignored) {}

            boolean produitChangeParChauffeur = produitEcran > 0 && produitEcran != ad.produit;
            boolean presetChangeParChauffeur  = presetEcran > 0 && Math.abs(presetEcran - ad.preset) > 0.05;

            final int fProduit = produitChangeParChauffeur ? produitEcran : ad.produit;
            final double fPreset = presetChangeParChauffeur ? presetEcran : ad.preset;

            if (produitChangeParChauffeur || presetChangeParChauffeur) {
                LogBus.api(node, "[LANCER-DEPUIS-STORE] changement chauffeur pris en compte — produit "
                    + ad.produit + "→" + fProduit + ", preset " + ad.preset + "L→" + fPreset + "L");
            }

            android.util.Log.i("RegisterTabFragment",
                "lancerDepuisStore: wo=" + fWoNum + " node=" + fNode + " preset=" + fPreset);

            // ✅ Vérifier que le controller du tab est prêt — pas créer nouveau facade
            // ✅ FIX (11 nov 2026, demande Paul — « le bouton vert fait comme si on arrive du deep link : on reconnecte le
            // registre et on fait la livraison ; si le BT n'est pas revenu, écran support ») — avant, un registre non
            // connecté bloquait le bouton avec un simple toast. Maintenant le deep link interne ci-dessous prend le relais :
            // il reconnecte (recherche BT/USB, diagnostic) puis lance la livraison, ou ouvre l'alerte de la flamme / le
            // support (Reconnecter, Ouvrir un ticket, Plus tard) si le registre reste introuvable.
            boolean registreJoignable = controller != null
                && controller.getState() != com.pa.lcr.lcp.DeliveryState.DISCONNECTED;
            if (registreJoignable) {
                if (!verifierIoAvantAction("LANCER_LIVRAISON")) return;
            } else {
                LogBus.api(node, "[LANCER-DEPUIS-STORE] registre non connecté — le deep link interne reconnecte puis lance la livraison");
                android.widget.Toast.makeText(requireContext(),
                    "Reconnexion au registre…", android.widget.Toast.LENGTH_SHORT).show();
            }

            // ✅ CORRIGÉ (4 sept 2026, demande Paul — "je le ferai passer
            // par la même place... il peut sauter la partie pour activer
            // le tab dans lancerLivraison() car il vient de le faire") —
            // trouvé, en creusant plus loin : cette fonction armait
            // DIRECTEMENT (api_deliveryOneShotStart) PUIS renvoyait un
            // deep link à elle-même "pour poll FSM" — un vrai DOUBLE
            // armement pour la même livraison (une fois ici, une
            // deuxième fois quand ce deep link relancé déclenchait
            // lancerLivraison() à son tour). Simplifié : n'arme plus
            // jamais directement — prépare et envoie seulement le deep
            // link, qui fait tout le travail (validation produit,
            // sale_number, preset, activation transport — idempotente,
            // vérifiée sûre à rappeler — puis le vrai armement) via le
            // même chemin unifié que new C et le deep link authentique.
            try {
                android.net.Uri uri = android.net.Uri.parse(
                    "lcrdemo://livraison"
                    + "?wonum="    + android.net.Uri.encode(fWoNum)
                    + "&woid="     + android.net.Uri.encode(fWoIdGuid)
                    + "&btmac="    + android.net.Uri.encode(fMac)
                    + "&serialid=" + android.net.Uri.encode(fSerialId)
                    + "&lcrnode="  + fNode
                    + "&produit="  + fProduit
                    + "&preset="   + (int) fPreset
                    + "&orgurl="   + android.net.Uri.encode(
                        com.pa.lcrdemo.config.LcrConfig.getDataverseUrl(requireContext())));
                android.content.Intent intent = new android.content.Intent(
                    android.content.Intent.ACTION_VIEW, uri);
                intent.setPackage(requireContext().getPackageName());
                requireContext().startActivity(intent);
                // ✅ CORRIGÉ (4 sept 2026, demande Paul — "j'ai quand même
                // besoin de la trace dans support") — même erreur déjà
                // apprise aujourd'hui : android.util.Log est invisible
                // dans la trace support (LogBus). Tag distinctif pour
                // identifier clairement ce chemin précis (reprise via
                // ActiveDeliveryStore), pas confondu avec un vrai deep
                // link externe de FieldService.
                LogBus.api(node, "[LANCER-DEPUIS-STORE] deep link envoyé (armement unique, ex-double appel corrigé) — wo="
                    + fWoNum + " ticket/produit=" + fProduit + " preset=" + fPreset);
            } catch (Exception e) {
                android.util.Log.e("RegisterTabFragment",
                    "lancerDepuisStore ERR: " + e.getMessage());
                LogBus.api(node, "[LANCER-DEPUIS-STORE] ERR: " + e.getMessage());
                ui.post(() -> surErreurConnexion(e, "LANCER_LIVRAISON"));
            }

        } catch (Exception e) {
            android.util.Log.e("RegisterTabFragment",
                "lancerDepuisStore ERR: " + e.getMessage());
            android.widget.Toast.makeText(getContext(),
                "Erreur lancement: " + e.getMessage(),
                android.widget.Toast.LENGTH_LONG).show();
        }
    }
    private int node = 250;
    private int from = 255;

    private TextView txtLcrNode, txtFrom, txtSerialId, txtTicketNo, txtTicketPending;
    // ✅ AJOUTÉ (27 août 2026, demande Paul — "afficher le sales_number...
    // souligner lequel est utilisé")
    private TextView txtSaleNo;
    private TextView txtDeliveryUid;
    private TextView txtLive, txtQtyNet, txtQtyGross;
    // ✅ AJOUTÉ (27 août 2026, demande Paul — "afin de retrouver facilement")
    private TextView txtDecimalsInfo;
    private android.widget.AutoCompleteTextView spnProduct;
    private EditText edtPreset;
    private Button btnConnect, btnA, btnB, btnC, btnContinue, btnFinish;
    private android.view.View panelWoCumul;
    private android.widget.TextView txtWoCumulNet, txtWoCumulGross, txtWoCumulCount;
    private Button btnReprintTicket;
    private Button btnRetourWO;
    private Button btnCustomPrint;
    private Button btnTestPrinter;
    private Button btnAnnuler;
    private Button btnScanProducts;
    private NestedScrollView regRootScroll;
    private CheckBox cbShowLog, cbTxRx, cbLogTs;
    private View logPanel;
    private TextView txtLog;
    private ScrollView logScroll;
    private Button btnClearLog, btnCopyLog, btnScrollDown;

    private boolean logTsEnabled = false;
    private long logViewSinceMs = 0L;
    // ✅ AJOUTÉ (12 août 2026, demande Paul — "il y a qq chose qui ralentit
    // le tab") — trouvé : refreshLogView() reconstruisait TOUJOURS le texte
    // COMPLET (jusqu'à 400 lignes) et le remplaçait au complet via
    // setText() — toutes les 800ms tant que le log est visible. Un
    // setText() complet force Android à tout re-mesurer/re-disposer le
    // TextView à chaque fois, même si une seule ligne a changé. Avec les
    // dizaines de lignes/seconde générées pendant une livraison active
    // (documenté toute la journée), c'est un vrai coût UI répété, distinct
    // de tout ce qu'on a corrigé côté LCP aujourd'hui. Ce filigrane
    // (horodatage du dernier événement déjà affiché) permet maintenant de
    // n'ajouter (append) que les lignes VRAIMENT nouvelles, au lieu de
    // tout reconstruire.
    private long lastRenderedLogTs = 0L;
    // ✅ AJOUTÉ (12 août 2026) — vrai si au moins un événement a été généré
    // pendant RUNNING_FLOWING sans être affiché (voir scheduleLogRefresh).
    // Sert à déclencher le rattrapage exactement une fois à la sortie de
    // l'écoulement, plutôt que de continuer à vérifier en boucle.
    private volatile boolean logRefreshDeferredByFlowing = false;
    private int ticketPendingFlag = -1;
    private volatile String lastLiveText = null;
    // ✅ 12 nov 2026 (demande Paul — « l'écran simplifié suit le LIVE du tab ») : le tab est la SEULE source de vérité de la
    // liaison. Il surveille (lecture seule, 1 s) le lien BT du registre et l'état du contrôleur PENDANT une livraison et
    // écrit lui-même le diagnostic dans son LIVE ; l'écran simplifié ne fait que le lire. Aucune commande envoyée au registre.
    private volatile int liaisonPerdueCas = 0;        // 0 ok ; 1 BT connecté mais registre muet ; 2 BT du registre (Parani) injoignable
    private volatile boolean livraisonVue = false;    // une livraison RUNNING_FLOWING/PAUSED a été vue et n'est pas terminée
    private long liaisonPerdueDepuisMs = 0L;
    // Dernier signe de vie du registre reçu par le tab : chaque lecture net/gross réussie du cycle RUNNING_FLOWING (onLiveQty) et
    // le battement de cœur de 2 s (onLiveStatus) ne partent QUE si le registre vient de répondre. En RUNNING_FLOWING, ni nouveau
    // signe de vie ni confirmation de pause = lecture impossible = registre ou BT perdu.
    private volatile long dernierSignalVivantMs = 0L;
    private com.pa.lcr.lcp.DeliveryState etatPrecedentLiaison = null;
    private static final long SILENCE_FLOWING_MS = 8000L;
    private volatile boolean surveillanceLiaisonActive = false;
    private final Runnable surveillanceLiaisonRun = new Runnable() {
        @Override public void run() {
            if (!surveillanceLiaisonActive) return;
            try { evaluerLiaisonLive(); } catch (Throwable ignoredSl) {}
            try { ui.postDelayed(this, 1000L); } catch (Throwable ignoredSl2) {}
        }
    };
    // ✅ AJOUTÉ (28 août 2026, demande Paul — "pourquoi je n'ai plus de
    // sales_number dans la partie régistre") — voir usage plus bas dans
    // onLiveStatus(). Suit le dernier Sale Number réellement affiché, pour
    // ne rafraîchir l'écran que sur vrai changement.
    private volatile String lastDisplayedSaleNo = null;
    private volatile int lastDigits = 3;
    private volatile int lastDelCode = 0;
    private volatile long lastDelCodePollMs = 0L;
    private static final long DELCODE_POLL_MIN_MS = 800L;
    private volatile long lastHeaderValidateMs = 0L;
    private static final long HEADER_VALIDATE_MIN_MS = 5000L;
    private volatile boolean headerValidatedOnce = false;
    private volatile boolean logUserScrolling = false;
    private volatile long logUserScrollUntilMs = 0L;
    private boolean attemptedAutoAttachOnce = false;
    private boolean uiListenerAttached = false;
    private UsbManager usbManager;
    private DeliveryController controller;

    // ✅ AJOUTÉ (14 août 2026, demande Paul — "un guide pour le livreur pour
    // pas qu'il se demande qu'est-ce qui arrive") — léger, volontairement :
    // un seul TextView, pas de librairie d'animation, juste .animate().alpha()
    // natif (quasi gratuit). Réutilise les points de sortie déjà en place
    // (initSectionLog) — pas un système séparé, juste un deuxième récepteur
    // du même signal.
    private android.widget.TextView txtInitGuide;

    // ✅ AJOUTÉ (27 août 2026, demande Paul — "afficher le sales_number...
    // et mettre en souligné lequel est utilisé, comme ça le Support ne
    // cherchera pas la source du ticket_number envoyé à Dataverse") —
    // affiche les deux valeurs côte à côte dans le tab, avec un vrai
    // soulignement (SpannableString) sur celle réellement utilisée comme
    // identifiant final — visible directement à l'écran, sans fouiller
    // les logs. Appelée partout où txtTicketNo était mis à jour.
    private void afficherTicketEtSaleNumberAvecSoulignement(String ticketNo) {
        if (txtTicketNo == null) return;
        boolean estRepliSaleNumber = controller != null && controller.isDernierTicketSaleNumberFallback();
        String saleNo = controller != null ? controller.getDernierSaleNoConnu() : null;

        String texteTicket = "Ticket Number : " + (ticketNo == null ? "—" : ticketNo);
        android.text.SpannableString spanTicket = new android.text.SpannableString(texteTicket);
        if (!estRepliSaleNumber && ticketNo != null) {
            spanTicket.setSpan(new android.text.style.UnderlineSpan(), 0, texteTicket.length(), 0);
        }
        txtTicketNo.setText(spanTicket);

        if (txtSaleNo != null) {
            String texteSale = "Sale Number : " + (saleNo == null ? "—" : saleNo);
            android.text.SpannableString spanSale = new android.text.SpannableString(texteSale);
            if (estRepliSaleNumber && saleNo != null) {
                spanSale.setSpan(new android.text.style.UnderlineSpan(), 0, texteSale.length(), 0);
            }
            txtSaleNo.setText(spanSale);
        }
    }

    // ✅ AJOUTÉ (6 nov 2026, demande Paul — "ces messages je l'inclurais en dessous de la bande bleue
    // qui défile le temps que tout soit complété et doit disparaître lorsque terminé") — message du
    // guide d'init en cours, lu par l'écran simplifié (SimplifiedDriverOverlay) qui l'affiche sous la
    // bande bleue. null = aucun message. En mode simplifié, le bandeau flottant d'origine n'est plus
    // affiché (il se superposait à l'en-tête) ; en mode Admin il reste tel quel.
    private volatile String initGuideMsgPourSimplifie = null;
    String getInitGuideMessagePourSimplifie() { return initGuideMsgPourSimplifie; }

    // ✅ AJOUTÉ (21 déc 2026, demande Paul) — ticket en attente OUI/NON pour la bande bleue de l'écran simplifié : 1 = oui, 0 = non,
    // -1 = inconnu. Source : bit « ticket en attente » du dernier tick du contrôleur (aucun appel au registre), sinon la dernière
    // valeur lue à la validation.
    int getTicketEnAttentePourSimplifie() {
        try {
            DeliveryController c = controller;
            if (c != null) {
                int v = c.getTicketPendingConnu();
                if (v >= 0) return v;
            }
        } catch (Throwable ignored) {}
        return ticketPendingFlag;
    }

    private void showInitGuide(String texteAmical) {
        if (ui == null) return;
        initGuideMsgPourSimplifie = texteAmical;
        ui.post(() -> {
            if (txtInitGuide == null || !isAdded()) return;
            txtInitGuide.setText(texteAmical);
            if (!SimplifiedDriverOverlay.adminUnlocked) return; // mode simplifié : affiché sous la bande bleue
            txtInitGuide.animate().cancel();
            txtInitGuide.setVisibility(View.VISIBLE);
            txtInitGuide.animate().alpha(1f).setDuration(150).start();
        });
    }

    // ✅ AJOUTÉ (21 déc 2026, demande Paul — « le défilement continue "Application du produit et du preset du dernier ticket" ») —
    // ce message était posé par le scan des produits mais aucun code ne l'effaçait : il restait sous la bande bleue indéfiniment.
    // Efface le message SEULEMENT s'il est encore celui-là (ne touche pas à un message plus récent du guide d'init).
    private static final String MSG_GUIDE_DERNIER_TICKET = "Application du produit et du preset du dernier ticket...";
    private void fadeOutInitGuideSiMessage(String texte) {
        if (texte != null && texte.equals(initGuideMsgPourSimplifie)) fadeOutInitGuide();
    }

    private void fadeOutInitGuide() {
        if (ui == null) return;
        ui.postDelayed(() -> {
            initGuideMsgPourSimplifie = null; // l'écran simplifié efface son message en même temps
            if (txtInitGuide == null || !isAdded()) return;
            txtInitGuide.animate().cancel();
            txtInitGuide.animate().alpha(0f).setDuration(400)
                    .withEndAction(() -> { if (txtInitGuide != null) txtInitGuide.setVisibility(View.GONE); })
                    .start();
        }, 600); // petite pause pour que le dernier message soit lisible avant de s'effacer
    }

    // ✅ AJOUTÉ (13 août 2026, demande Paul — "on fait les sections") —
    // séquence d'initialisation en cascade : 6 sections, dans l'ordre,
    // chacune avec retry (3 tentatives) avant d'avancer, remplace les
    // mécanismes parallèles (validateHeaderAsync, runStatusBLikeButton,
    // triggerWoDetectionThrottled, l'auto-scan) qui tiraient tous sur le
    // registre à peu près en même temps sans ordre garanti. Une livraison
    // (bouton C ou deep link) exige l'approbation de TOUTES les sections
    // via peutDemarrerLivraison() — sauf PRODUIT_PRESET, qui peut être en
    // mode DÉGRADÉ (produit par défaut, pas de vrai scan) et compter quand
    // même comme approuvée.
    private enum InitSectionStatus { EN_ATTENTE, EN_COURS, OK, DEGRADE, ECHEC }
    // ✅ ÉLARGI (27 août 2026, demande Paul — "il devrait y en avoir 7,
    // celui de la comparaison produit du ticket précédent si BD vierge...
    // j'avais le bon produit dès le départ, je ne sais pas pourquoi") —
    // trouvé : cette comparaison existait déjà (lireActiveProductDepuisDeliverySummary),
    // mais tournait de façon complètement asynchrone, en dehors de la
    // séquence numérotée visible — invisible, sans étape propre. Ajoutée
    // ici comme vraie 7e section, synchrone, journalisée comme les autres.
    private enum InitSection { REGISTRE, PRODUIT, COMPARAISON_TICKET, PRESET, LIVE, RETOUR_WO, ACTION }
    private final java.util.Map<InitSection, InitSectionStatus> initSectionStatus =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int INIT_MAX_RETRIES = 3;

    // ✅ AJOUTÉ (13 août 2026) — valeurs validées par la séquence d'init,
    // déposées ici (pas écrites au registre tout de suite) — l'écriture
    // réelle (produit + preset ENSEMBLE) se fait au moment de l'armement,
    // comme c'était déjà le cas pour le preset seul.
    // ✅ CORRIGÉ (25 sept 2026, demande Paul) — visibilité élargie de
    // private à public : DeepLinkHandler.lancerLivraison() a besoin de
    // lire cette valeur — celle réellement résolue et validée par l'app
    // (COMPARAISON_TICKET et les autres étapes d'init), pas le
    // paramètre brut du deep link (qui peut être vide/0 sur une
    // livraison de continuation, FieldService supposant que l'app le
    // sait déjà) — même principe déjà établi pour initSequenceRunning.
    public volatile Integer initValidatedProductIdx = null; // 0-based (LCP List 0 : 0 = produit 1)
    // ✅ AJOUTÉ (25 sept 2026, demande Paul — "c'est cette valeur-là
    // qu'on veut, celle de la table produit... on reconstruit toujours
    // la table produit en arrivant sur le tab, car la description peut
    // changer pendant la journée... on doit être fidèle à ce que l'on
    // a dans le registre") — le Row COMPLET (description/code/type),
    // pas seulement l'index, capturé au même instant que
    // initValidatedProductIdx, directement depuis la même validation
    // déjà confirmée contre le registre — pour que DeepLinkHandler
    // n'ait jamais besoin d'une deuxième recherche séparée, qui
    // pourrait diverger de ce qui a vraiment été validé.
    public volatile com.pa.lcr.lcp.storage.RegisterProductStore.Row initValidatedProductRow = null;
    // ✅ AJOUTÉ (2 sept 2026, demande Paul — "ben c'est ca qui a placer
    // lancerlivraison() avant l'établissement conforme du tab????") —
    // trouvé : même avec focus=false (correctif 28 août),
    // showRegisterFragmentByKey() peut se redéclencher via la condition
    // currentTabKey==null dans upsertRegisterTabFromScan(), appelant
    // onTabActivated() → runInitSequence() SANS AUCUNE CONDITION, y
    // compris en pleine course pendant que lancerLivraison() est encore
    // en train de valider/armer CETTE MÊME livraison. Posé juste avant
    // l'armement physique, levé une fois l'écriture BD/JSON terminée —
    // onTabActivated() ne lance runInitSequence() que si ce drapeau est
    // faux, laissant lancerLivraison() terminer son travail en paix.
    public volatile boolean armementEnCoursParCetteSession = false;
    // ✅ AJOUTÉ (8 sept 2026, demande Paul — "avertir comment en cours
    // par deeplink, vs new c") — identifie QUI a posé
    // armementEnCoursParCetteSession, pour que le chemin refusé (deep
    // link ou New C) puisse afficher un vrai message distinguant les
    // deux, au lieu d'un refus générique.
    public volatile String armementEnCoursSource = null;
    // ✅ AJOUTÉ (4 sept 2026) — évite de redéclencher le filet CONNECTED à
    // chaque rappel onStateChanged tant qu'on reste dans le même état.
    private volatile boolean finalisationFiletCetteTransition = false;
    // ✅ AJOUTÉ (26 août 2026, demande Paul — "on a pas besoin de valider le
    // produit un coup que le premier scan a été complété et jumelé au
    // ticket de la dernière livraison à la BD vierge. jamais j'ai indiqué
    // d'avoir une validation à tous les tickets") — trouvé : onTicketInfo()
    // relançait applierDescriptionsProduits() à CHAQUE nouveau ticket, sans
    // jamais vérifier si le produit était déjà résolu avec succès pour ce
    // tab. Une fois vraiment résolu (correspondance texte, propane, OU
    // dernier ticket connu — pas juste le défaut "produit 1" par manque de
    // données), plus besoin de re-vérifier à chaque changement de ticket —
    // le produit dans la citerne ne change pas d'une livraison à l'autre
    // sur le même camion.
    // ✅ RENDU ACCESSIBLE (4 sept 2026, demande Paul — "corrige ça" — la
    // course où applierDescriptionsProduits() est interrompue en plein
    // vol par un armement trop rapide) — permet à lancerLivraison()
    // (DeepLinkHandler, même package) d'attendre vraiment ce signal
    // avant l'armement physique, au lieu de foncer sans savoir si la
    // résolution produit a eu le temps de finir.
    volatile boolean produitDejaResoluPourCetteSession = false;
    // ✅ AJOUTÉ (28 août 2026, demande Paul — "on va ajouter le ticket de
    // livraison en table avec le statut running_flowing... si jamais on a
    // un crash une réinstallation on veut être en mesure de la reprendre
    // là où elle est") — évite de retenter la récupération à chaque appel
    // de etatLivraisonActiveDetecte() (appelée plusieurs fois par
    // session, voir son propre commentaire) — une seule tentative
    // suffit.
    private volatile boolean recuperationRunningFlowingTentee = false;
    private volatile int recuperationRetries = 0;
    // ✅ AJOUTÉ (28 août 2026, même correctif) — drapeau séparé pour le
    // cas "CONNECTED avec filet de sécurité orphelin" — distinct du cas
    // RUNNING_FLOWING ci-dessus, pour que les deux puissent se déclencher
    // indépendamment dans une même session si l'état passe de l'un à
    // l'autre.
    private volatile boolean finalisationOrphelineTentee = false;
    // ✅ AJOUTÉ (28 août 2026, demande Paul — "la vérification du produit
    // n'a pas été exécutée avant le running_flowing pourquoi... la
    // validation du produit doit être faite avant, il y a des
    // conséquences de livrer un mauvais produit") — trouvé : l'étape
    // PRODUIT de l'init est "fire-and-forget" (commentaire du 14 août le
    // confirme) — marquée "OK" en moins de 50ms, sans jamais attendre la
    // vraie fin du scan matériel. btnC (NEW_C, démarrer une livraison)
    // n'attendait que "connected" — aucune garantie que le scan ait eu le
    // temps de se conclure avant qu'un clic rapide ne puisse démarrer la
    // livraison. Ce drapeau reflète la VRAIE conclusion du scan
    // (peu importe succès/échec) — posé via signalerFinScanProduit(),
    // jamais directement, pour garantir qu'il se pose sur TOUS les
    // chemins de sortie de autoScanProduitsSiNecessaire(), même
    // asynchrones.
    // ✅ RENDU ACCESSIBLE (4 sept 2026, demande Paul — "assure-toi qu'aucun
    // processus passe par dessus un autre") — ce garde existait déjà pour
    // new C (via peutDemarrerLivraison()), mais lancerLivraison() (chemin
    // deep link) ne le vérifiait jamais — c'est pour ça que la course sur
    // le produit ne touchait que le deep link, jamais new C.
    volatile boolean produitVerificationTerminee = false;

    // ✅ AJOUTÉ (8 sept 2026, demande Paul — "je veux que ça arrête de
    // tourner en rond") — trouvé, confirmé par logcat réel :
    // prefillFromDeepLink() est déjà appelée depuis PLUSIEURS chemins
    // différents pour un seul et même deep link (resolveIfActiveMatches,
    // lancerLivraison, lancerLivraisonViaTabExistant — tous existants
    // avant aujourd'hui, inoffensifs avant puisque cette fonction ne
    // faisait que remettre deux drapeaux à false). Depuis l'ajout de
    // runInitSequence() dans le même geste, ces appels redondants (vus
    // dans le vrai logcat : 3 fois en moins de 20ms pour le même
    // woIdGuid) déclenchaient chacun une vraie tentative d'init en
    // parallèle des autres — contention réelle sur le lien BT/LCP,
    // confirmée par l'échec REGISTRE observé juste après. Debounce par
    // woIdGuid : un vrai nouveau WO redéclenche toujours le cycle
    // complet, mais un rappel pour le MÊME woIdGuid dans les 2 secondes
    // qui suivent (même rafale d'appels redondants pour le même
    // événement) est ignoré — assez large pour couvrir la rafale
    // observée (quelques dizaines de ms), assez court pour ne jamais
    // bloquer une vraie nouvelle livraison sur ce même WO plus tard.
    private volatile String lastReinitWoIdGuid = null;
    private volatile long lastReinitAtMs = 0L;

    // ✅ AJOUTÉ (28 août 2026, demande Paul — "pas encore réglé le produit
    // avant le running flowing") — expose ce drapeau à DeepLinkHandler.
    // lancerLivraison() (le vrai chemin d'armement par deep link) armait
    // la livraison IMMÉDIATEMENT, sans jamais attendre ce drapeau — seul
    // btnC (bouton local) le vérifiait. Confirmé par log réel : le scan
    // démarre, et moins d'une seconde plus tard la livraison est déjà en
    // RUNNING_FLOWING, sans que le scan n'ait eu la chance de conclure.
    public boolean isProduitVerificationTerminee() {
        return produitVerificationTerminee;
    }

    // ✅ AJOUTÉ (28 août 2026, demande Paul — "tu as oublié la règle si
    // c'est pas le bon produit on cancel la livraison defacto") — expose
    // la raison de désaccord produit à DeepLinkHandler, pour que
    // lancerLivraison() (le vrai chemin d'armement) puisse aussi refuser
    // l'armement si le scan a CONCLU mais a trouvé le MAUVAIS produit —
    // pas seulement "la validation n'a pas eu le temps de conclure".
    // Cette règle existait déjà pour le bouton local (startNewDeliveryC())
    // mais n'avait jamais été répliquée ici.
    public String getProduitDeepLinkIntrouvableRaison() {
        return produitDeepLinkIntrouvableRaison;
    }

    // ✅ AJOUTÉ (28 août 2026, même correctif) — expose la vraie fonction
    // centrale (peutDemarrerLivraison(), utilisée par le bouton local) à
    // DeepLinkHandler, pour que lancerLivraison() vérifie exactement la
    // même chose — les 7 étapes de l'init, pas seulement le produit
    // isolément.
    public boolean isPeutDemarrerLivraison() {
        // ✅ CORRIGÉ (14 oct 2026, demande Paul) — pour un VRAI deep link
        // (woIdGuid connu), l'armement exige en plus : cycle d'init terminé,
        // et étape PRODUIT conclue POUR CE woIdGuid. Ne change pas
        // peutDemarrerLivraison() (bouton local New C inchangé).
        if (initSequenceRunning.get()) return false;
        if (!peutDemarrerLivraison()) return false;
        String guid = currentWoIdGuid;
        if (guid != null && !guid.isEmpty() && !guid.equals(produitSectionWoGuid)) return false;
        return true;
    }

    /** Vrai si l'étape REGISTRE (1/7) du dernier cycle d'init a échoué (contrôleur arrêté / registre injoignable). */
    public boolean isRegistreInitEchec() {
        try { return initSectionStatus.get(InitSection.REGISTRE) == InitSectionStatus.ECHEC; }
        catch (Exception e) { return false; }
    }

    // ✅ AJOUTÉ (20 oct 2026, demande Paul — refus erreur_init_non_approuvee sans qu'on sache quelle
    // condition de isPeutDemarrerLivraison() restait fausse : aucune n'était journalisée). Lecture seule,
    // ne change aucune décision : reprend exactement les mêmes conditions et les nomme.
    public String diagnosticPorteArmement() {
        try {
            StringBuilder sb = new StringBuilder("[ARMEMENT-PORTE] ");
            sb.append("initEnCours=").append(initSequenceRunning.get());
            for (InitSection sec : InitSection.values()) sb.append(' ').append(sec).append('=').append(initSectionStatus.get(sec));
            sb.append(" produitVerificationTerminee=").append(produitVerificationTerminee);
            sb.append(" peutDemarrer=").append(peutDemarrerLivraison());
            sb.append(" currentWoNum=").append(currentWoNum);
            sb.append(" currentWoIdGuid=").append(currentWoIdGuid);
            sb.append(" produitSectionWoGuid=").append(produitSectionWoGuid);
            return sb.toString();
        } catch (Exception e) {
            return "[ARMEMENT-PORTE] diagnostic indisponible: " + e.getMessage();
        }
    }

    private void signalerFinScanProduit(java.util.concurrent.CountDownLatch doneSignal) {
        produitVerificationTerminee = true;
        if (doneSignal != null) doneSignal.countDown();
    }
    // ✅ AJOUTÉ (26 août 2026, demande Paul — "s'il arrive de deeplink il
    // applique son produit et valide aussi si le produit est bien présent
    // dans la liste de produit déjà scanné, si non il annule la
    // livraison") — non-null seulement si un produit était attendu du
    // deep link et jamais trouvé parmi les produits déjà scannés du
    // registre. Vérifié par peutDemarrerLivraison() pour bloquer NEW dans
    // ce cas précis, avec une vraie raison affichée.
    private volatile String produitDeepLinkIntrouvableRaison = null;
    // ✅ AJOUTÉ (14 oct 2026, demande Paul — "il faut vraiment que le produit
    // soit validé avant l'armement") — woIdGuid pour lequel l'étape PRODUIT
    // (2/7) a réellement CONCLU (produit trouvé, ou introuvable avec
    // produitDeepLinkIntrouvableRaison posée). produitVerificationTerminee
    // seul ne suffit pas : il peut venir de la livraison précédente.
    private volatile String produitSectionWoGuid = null;
    // woIdGuid pour lequel un cycle d'init a déjà été relancé parce que le deep
    // link est arrivé après l'étape PRODUIT d'un cycle déjà en vol (une seule
    // relance par woIdGuid, jamais de boucle).
    private volatile String relanceInitPourGuid = null;
    // vrai seulement si le cycle d'init en cours (ou le dernier) est arrivé à l'étape PRODUIT
    private volatile boolean produitSectionAtteinte = false;
    // ✅ CORRIGÉ (25 sept 2026, demande Paul) — même raison que
    // initValidatedProductIdx juste au-dessus.
    public volatile Double initValidatedPresetL = null;

    private void initSectionLog(InitSection section, int idx, String result) {
        InitSectionStatus st = initSectionStatus.get(section);
        // ✅ CORRIGÉ (26 août 2026, demande Paul — "je crois que le preset a
        // été oublié??") — trouvé, MÊME bug que celui déjà corrigé
        // aujourd'hui pour le garde d'entrée/sortie de runInitSequence,
        // mais jamais appliqué ICI — le détail de CHAQUE section (pas
        // seulement PRESET) n'allait qu'au logcat, jamais à Support. C'est
        // pour ça qu'aucune trace de section n'apparaissait dans aucun des
        // logs envoyés aujourd'hui, malgré tout le reste déjà corrigé.
        LogBus.api(node, "[INIT " + idx + "/7] " + section.name() + " — " + result
                + " (statut=" + (st != null ? st.name() : "?") + ")");
        android.util.Log.i("InitSeq", "[INIT " + idx + "/7] " + section.name() + " — " + result
                + " (statut=" + (st != null ? st.name() : "?") + ")");
        // ✅ AJOUTÉ (14 août 2026) — même signal, texte amical pour le
        // chauffeur au lieu du format technique du log.
        String amical;
        switch (section) {
            case REGISTRE: amical = "Connexion au registre..."; break;
            case PRODUIT: amical = "Vérification du produit..."; break;
            case PRESET: amical = "Préparation du preset..."; break;
            case LIVE: amical = "Lecture des données en direct..."; break;
            case RETOUR_WO: amical = "Recherche du bon de travail..."; break;
            case ACTION: amical = "Prêt."; break;
            default: amical = "Préparation..."; break;
        }
        if (st == InitSectionStatus.OK || st == InitSectionStatus.DEGRADE) {
            showInitGuide(amical);
        }
        if (section == InitSection.ACTION && st == InitSectionStatus.OK) {
            fadeOutInitGuide(); // CONNECTED READY — on efface pour laisser la place au démarrage
        }
    }

    /** true si TOUTES les sections requises sont approuvées (PRODUIT/PRESET
     *  peuvent être DEGRADE et compter comme approuvées quand même). */
    // ✅ CORRIGÉ (14 août 2026, demande Paul — "je ne suis pas en ticket
    // pending, j'ai le net et gross, mais si je fais new C, rien ne se
    // passe") — trouvé un vrai bug bloquant : un statut jamais suivi
    // (initSectionStatus.get() retourne null — tab qui n'est jamais passé
    // par runInitSequence(), ex: tab déjà ouvert avant ce changement, ou
    // activé par un autre chemin) était traité comme un ÉCHEC PERMANENT
    // ("null != OK" est vrai), bloquant silencieusement le bouton pour
    // toujours, même sur un tab visiblement fonctionnel (net/gross
    // affichés, preuve que la connexion marche). Corrigé : null (jamais
    // suivi) n'est plus un blocage — seul un statut EXPLICITEMENT
    // EN_COURS ou ÉCHEC bloque vraiment. Ça préserve l'intention d'origine
    // (attendre pendant une vraie initialisation en cours) sans jamais
    // condamner un tab dont le suivi n'a simplement jamais démarré.
    // ✅ CORRIGÉ (28 août 2026, demande Paul — "je veux que tu me
    // redonnes et que tu respectes les étapes du init de 1 à 7") —
    // trouvé : cette fonction centrale (déjà utilisée par le bouton
    // local) vérifiait initSectionStatus.get(PRODUIT) — un statut
    // "fire-and-forget", marqué OK/DÉGRADÉ en moins de 50ms, JAMAIS
    // quand le vrai scan matériel a vraiment conclu (confirmé
    // aujourd'hui, voir produitVerificationTerminee). Corrigé pour
    // vérifier le VRAI drapeau — une seule fonction centrale, fiable,
    // à utiliser PARTOUT (bouton local, deep link, lancerDepuisStore)
    // au lieu de dupliquer une logique de vérification séparée à
    // chaque endroit.
    private boolean peutDemarrerLivraison() {
        for (InitSection s : new InitSection[]{InitSection.REGISTRE, InitSection.LIVE, InitSection.RETOUR_WO}) {
            InitSectionStatus st = initSectionStatus.get(s);
            if (st == InitSectionStatus.EN_COURS || st == InitSectionStatus.ECHEC) return false;
        }
        if (!produitVerificationTerminee) return false;
        InitSectionStatus preset = initSectionStatus.get(InitSection.PRESET);
        if (preset == InitSectionStatus.EN_COURS || preset == InitSectionStatus.ECHEC) return false;
        return true;
    }

    /** Enveloppe générique : jusqu'à 3 tentatives avant d'abandonner (ECHEC),
     *  ou DEGRADE si allowDegraded=true. step doit retourner true en cas de
     *  succès. Bloquant volontairement — appelé depuis safeBg()/un thread
     *  dédié, jamais depuis le thread UI. */
    private boolean runSectionWithRetry(InitSection section, int idx, boolean allowDegraded,
                                          java.util.concurrent.Callable<Boolean> step) {
        initSectionStatus.put(section, InitSectionStatus.EN_COURS);
        for (int attempt = 1; attempt <= INIT_MAX_RETRIES; attempt++) {
            try {
                if (Boolean.TRUE.equals(step.call())) {
                    initSectionStatus.put(section, InitSectionStatus.OK);
                    initSectionLog(section, idx, "OK (tentative " + attempt + "/" + INIT_MAX_RETRIES + ")");
                    pauseLisibiliteGuide();
                    return true;
                }
            } catch (Exception e) {
                initSectionLog(section, idx, "tentative " + attempt + "/" + INIT_MAX_RETRIES + " échouée: " + e.getMessage());
            }
        }
        if (allowDegraded) {
            initSectionStatus.put(section, InitSectionStatus.DEGRADE);
            initSectionLog(section, idx, "DÉGRADÉ après " + INIT_MAX_RETRIES + " tentatives — valeur par défaut utilisée");
        } else {
            initSectionStatus.put(section, InitSectionStatus.ECHEC);
            initSectionLog(section, idx, "ÉCHEC après " + INIT_MAX_RETRIES + " tentatives");
        }
        pauseLisibiliteGuide();
        return false;
    }

    // ✅ AJOUTÉ (14 août 2026, demande Paul — "je ne vois pas les écrans
    // pour la transition entre les étapes") — les sections 2 à 5 ne font
    // que DÉCLENCHER du travail async (autoScanProduitsSiNecessaire,
    // requestLiveSample, rechercherWoDepuisRegistre — toutes fire-and-
    // forget, retournent true immédiatement sans attendre la vraie
    // réponse). Une fois REGISTRE connecté, toute la séquence défilait en
    // moins de 50ms — le texte du guide changeait trop vite pour être lu,
    // même si le mécanisme fonctionnait correctement. Pause de lisibilité
    // pure, SANS ralentir le vrai travail (déjà lancé en async au moment
    // où cette pause commence) — on est déjà sur le thread dédié
    // (safeBg), jamais l'UI, donc sans risque de geler l'affichage.
    private void pauseLisibiliteGuide() {
        try { Thread.sleep(500); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }

    /** Point d'entrée unique — remplace les postDelayed dispersés de
     *  onTabActivated(). Tourne sur un thread dédié (safeBg), jamais l'UI. */
    // ✅ AJOUTÉ (14 août 2026, demande Paul — trouvé par log réel : la
    // séquence tournait DEUX FOIS coup sur coup, 09:50:16.741 puis
    // 09:50:18.771, déclenchée par deux événements d'activation du tab
    // distincts (resolveIfActiveMatches + onConfigureMediaActivated). Même
    // catégorie de doublon que ceux réglés ailleurs aujourd'hui — un simple
    // flag empêche une deuxième exécution de partir tant que la première
    // n'est pas terminée.
    // ✅ CORRIGÉ (23 sept 2026, demande Paul) — visibilité élargie de
    // private à public : DeepLinkHandler.lancerLivraison() a besoin de
    // lire cet état pour garantir la linéarité stricte (attendre la fin
    // réelle du cycle d'init précédent avant de procéder), même
    // principe déjà établi pour armementEnCoursParCetteSession
    // juste au-dessus.
    public final java.util.concurrent.atomic.AtomicBoolean initSequenceRunning =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    // ✅ AJOUTÉ (26 août 2026, demande Paul) — vérification centralisée,
    // réutilisée entre chaque section de runInitSequence() ET à l'entrée
    // de onTabActivated()/applierDescriptionsProduits(). Une seule
    // définition de "qu'est-ce qu'une livraison active" dans tout le
    // fichier — jamais plus besoin de répéter la même liste d'états.
    // ✅ CORRIGÉ (27 août 2026, demande Paul — "pourquoi j'ai plusieurs...
    // séquence interrompue") — trouvé : le message était identique peu
    // importe l'appelant (runInitSequence, onTabActivated,
    // applierDescriptionsProduits), rendant le diagnostic trompeur — un
    // log qui semblait montrer runInitSequence() interrompue 8 fois
    // d'affilée était en fait 7 appels totalement différents (guards
    // d'autres méthodes), un seul étant la vraie séquence. Paramètre
    // "source" ajouté pour dire honnêtement d'où vient chaque appel.
    // ✅ AJOUTÉ (14 sept 2026, demande Paul — "je n'ai pas le
    // running_flowing et je n'ai pas la livraison complétée. pourquoi" —
    // confirmé par le registre : SaleNumber avancé (s'incrémente au
    // DÉBUT d'une livraison, Champ #22) et delCode identique au motif
    // d'une vraie fin — une livraison a démarré ET terminé pendant que
    // l'app était totalement absente, aucune trace ni en BD ni en
    // backup JSON) — 4e filet, après élimination des trois autres
    // (suivi en direct, RECUP-RUNNING, FILET-CONNECTED — tous les trois
    // exigent soit que l'app tourne pendant la livraison, soit un
    // historique déjà écrit). Ne dépend d'AUCUN historique préexistant —
    // lit l'état matériel du registre directement, à la première
    // connexion sur ce tab. Idempotent : si une trace existe déjà
    // (BD OU backup), ne fait rien — jamais de double écriture.
    private void reconstructionAFroidSiLivraisonOrphelinneSurRegistre() {
        if (controller == null) return;
        com.pa.lcr.lcp.DeliveryState stFroid = controller.getState();
        // Seulement au repos — une livraison active (RUNNING_FLOWING, etc.)
        // est déjà couverte par les autres filets, pas celui-ci.
        if (stFroid != com.pa.lcr.lcp.DeliveryState.CONNECTED
                && stFroid != com.pa.lcr.lcp.DeliveryState.IDLE) return;

        int dcFroid = controller.getLastDelCode();
        boolean presetAtteintFroid =
            (dcFroid & com.pa.lcr.lcp.LcpLink.DC_NET_PRESET_REACHED) != 0
            || (dcFroid & com.pa.lcr.lcp.LcpLink.DC_GROSS_PRESET_REACHED) != 0;
        if (!presetAtteintFroid) return; // rien à reconstruire, pas de résidu de fin

        String ticketFroid = null;
        try { ticketFroid = controller.api_readTicketNo23Frais(); } catch (Exception ignored) {}
        if (ticketFroid == null || ticketFroid.trim().isEmpty() || "0".equals(ticketFroid.trim())) {
            try { ticketFroid = controller.api_readSaleNumberRaw(); } catch (Exception ignored) {}
        }
        if (ticketFroid == null || ticketFroid.trim().isEmpty() || "0".equals(ticketFroid.trim())) return;
        final String ticketFroidFinal = ticketFroid.trim();

        // Déjà connu (BD locale) ? Ne reconstruit jamais par-dessus une
        // trace déjà existante.
        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbFroid =
            new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow existingFroid;
        try {
            existingFroid = dbFroid.getByTicketNo(ticketFroidFinal);
        } finally {
            try { dbFroid.close(); } catch (Exception ignored) {}
        }
        if (existingFroid != null) return;

        // Déjà un backup JSON sur la tablette (survit à une réinstallation) ?
        com.pa.lcr.lcp.storage.LocalDeliveryBackup.BackupMatch backupExistant =
            com.pa.lcr.lcp.storage.LocalDeliveryBackup.findLatestByTicketNo(requireContext(), ticketFroidFinal);
        if (backupExistant != null) return;

        // ✅ AJOUTÉ (18 sept 2026, demande Paul — "pourquoi j'ai ça reviens
        // avec le delivery-uid.json pour la fin et le fichier json pour
        // le running_flowing" — confirmé par les fichiers réels : des
        // fantômes RECONSTRUCTION_FROIDE (wo_num vide dans le nom de
        // fichier, "filgo_livraison__242.json") apparaissaient pour des
        // tickets DÉJÀ suivis normalement et déjà synchronisés) — trouvé :
        // les deux gardes ci-dessus (BD locale, JSON local) ne couvrent
        // pas le cas où la trace locale a fini par disparaître (BD
        // purgée, ou JSON déjà nettoyé par cleanupOldBackupsAsync — ne
        // garde que les 3 dernières livraisons SYNCED) alors que
        // Dataverse, lui, garde la vraie trace indéfiniment. Avant de
        // conclure "jamais vue par l'app", vérifie maintenant aussi
        // Dataverse (pullDeliveryByTicket, déjà utilisé ailleurs pour ce
        // même usage) — s'il la trouve là-bas, il restaure lui-même la
        // ligne BD locale au passage, donc plus besoin de reconstruire
        // un fantôme. Best-effort : si le token échoue (hors ligne),
        // continue quand même vers la reconstruction — mieux vaut un
        // vrai filet imparfait que pas de filet du tout quand
        // Dataverse est injoignable.
        final boolean[] trouveDansDataverse = { false };
        try {
            java.util.concurrent.CountDownLatch latchFroid = new java.util.concurrent.CountDownLatch(1);
            com.pa.lcrdemo.auth.MsalTokenProvider msalFroid =
                new com.pa.lcrdemo.auth.MsalTokenProvider(requireContext());
            msalFroid.acquireTokenSilentFromWorker(new com.pa.lcrdemo.auth.MsalTokenProvider.TokenCallback() {
                @Override public void onSuccess(String token) {
                    try {
                        trouveDansDataverse[0] = com.pa.lcrdemo.dataverse.LcrDeliverySync.pullDeliveryByTicket(
                            requireContext().getApplicationContext(), token, serialFromArgs, node, ticketFroidFinal);
                    } catch (Exception ignoredPull) {
                    } finally {
                        latchFroid.countDown();
                    }
                }
                @Override public void onError(Exception e) {
                    latchFroid.countDown();
                }
            });
            latchFroid.await(8, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception ignoredFroidToken) {}
        if (trouveDansDataverse[0]) {
            LogBus.api(node, "[RECONSTRUCTION-FROID] ticket=" + ticketFroidFinal
                + " — trouvé sur Dataverse (trace locale perdue, pas une vraie orpheline) — reconstruction sautée");
            return;
        }

        LogBus.api(node, "[RECONSTRUCTION-FROID] ticket=" + ticketFroidFinal
            + " — CONNECTED/IDLE + preset atteint (delCode=0x" + Integer.toHexString(dcFroid)
            + "), AUCUNE trace locale (ni BD, ni backup) — livraison probablement démarrée et"
            + " terminée pendant que l'app était absente. Reconstruction depuis le registre.");

        double[] ngFroid = controller.readNetGrossFromHardware();
        double netFroid = ngFroid[0] >= 0 ? ngFroid[0] : 0;
        double grossFroid = ngFroid[1] >= 0 ? ngFroid[1] : 0;

        // Produit inconnu à ce stade (aucun jobId/armement local pour le
        // retrouver) — reconstruction honnête sur ce qu'elle sait
        // vraiment, plutôt que de deviner un produit. FieldService/Dataverse
        // peuvent réconcilier manuellement avec ce sale_no.
        android.content.ContentValues cvFroid =
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.construireLivraisonComplete(
                "", "", "", ticketFroidFinal, ticketFroidFinal,
                netFroid, grossFroid, serialFromArgs, node,
                (tabTransportKey != null ? tabTransportKey.trim() : ""),
                0, "", "", -1, 0.0,
                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_ORIGINAL,
                "LIVRAISON",
                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING,
                "{\"status\":\"RECONSTRUCTION_FROIDE\",\"note\":\"livraison jamais vue par l'app, reconstruite depuis l'etat du registre a la reconnexion\"}");
        cvFroid.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SOURCE, "RECONSTRUCTION_FROIDE");
        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbFroid2 =
            new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
        try {
            dbFroid2.insertDelivery(cvFroid);
        } finally {
            try { dbFroid2.close(); } catch (Exception ignored) {}
        }

        org.json.JSONObject backupPayloadFroid;
        try {
            backupPayloadFroid =
                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.construireJsonLivraisonComplet(
                    "", "", "", ticketFroidFinal, ticketFroidFinal,
                    netFroid, grossFroid, serialFromArgs, node,
                    (tabTransportKey != null ? tabTransportKey.trim() : ""),
                    0, "", "", -1, 0.0,
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_ORIGINAL,
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING,
                    "{\"status\":\"RECONSTRUCTION_FROIDE\",\"note\":\"livraison jamais vue par l'app, reconstruite depuis l'etat du registre a la reconnexion\"}");
        } catch (org.json.JSONException eJsonFroid) {
            // ✅ CORRIGÉ (17 sept 2026) — construireJsonLivraisonComplet()
            // déclare throws JSONException, jamais attrapé ici (bloquait
            // la compilation CI). La BD locale (cvFroid, juste au-dessus)
            // est déjà écrite à ce stade — ne pas perdre CETTE trace pour
            // un backup JSON en échec, best-effort comme le reste du
            // fichier : on log et on continue sans le fichier JSON.
            android.util.Log.w("RECONSTRUCTION-FROID", "construireJsonLivraisonComplet ERR (non-bloquant): " + eJsonFroid.getMessage());
            backupPayloadFroid = null;
        }
        if (backupPayloadFroid != null) {
            com.pa.lcr.lcp.storage.LocalDeliveryBackup.backupDeliveryAsync(
                requireContext().getApplicationContext(), "", ticketFroidFinal, backupPayloadFroid);
        }

        try {
            com.pa.lcrdemo.dataverse.DeliverySyncScheduler.triggerNow(requireContext());
        } catch (Exception ignoredSyncTrigger) {}

        LogBus.api(node, "[RECONSTRUCTION-FROID] ticket=" + ticketFroidFinal
            + " — enregistré en BD + backup JSON, net=" + netFroid + " gross=" + grossFroid
            + " — produit inconnu, à réconcilier manuellement avec sale_no=" + ticketFroidFinal);
    }

    private boolean etatLivraisonActiveDetecte(String source) {
        if (controller == null) return false;
        DeliveryState st = controller.getState();
        boolean actif = st == DeliveryState.PRESTART || st == DeliveryState.STARTING
                || st == DeliveryState.RUNNING_FLOWING || st == DeliveryState.RUNNING_PAUSED
                || st == DeliveryState.ENDING;
        if (actif) {
            LogBus.api(node, "[INIT] " + source + " — livraison active, sauté (état=" + st + ")");
        }
        // ✅ AJOUTÉ (28 août 2026, même correctif) — au retour dans le tab
        // pendant que le registre est RÉELLEMENT RUNNING_FLOWING (crash
        // de l'app, pas du registre — le flow physique continue), on
        // retrouve la ligne "filet de sécurité" créée à l'armement (par
        // wo_num/serial_id, jamais un nouveau job_id — un job_id est
        // généré UNE SEULE FOIS, à l'armement, jamais à la reprise) et on
        // tente au mieux une relecture fraîche. Une seule fois par
        // session (recuperationRunningFlowingTentee). Best-effort —
        // aucune tentative ne bloque ni n'échoue bruyamment; si rien
        // n'est trouvé, tant pis, ce n'est pas grave (comme demandé).
        if ((st == DeliveryState.RUNNING_FLOWING || st == DeliveryState.RUNNING_PAUSED) && !recuperationRunningFlowingTentee
                && !com.pa.lcrdemo.DeepLinkHandler.isPollActif()) {
            recuperationRunningFlowingTentee = true;
            safeBg(() -> tenterRecuperationRunningFlowing());
        }
        // ✅ AJOUTÉ (28 août 2026, demande Paul — "pourquoi j'avais le json
        // et là je ne l'ai plus... revois le processus au complet") —
        // trouvé (log réel confirmé) : le sondage automatique
        // (pollJobUntilDone) a un timeout de 10 minutes — si la vraie fin
        // de livraison survient APRÈS ce délai (confirmé : 21m46s dans le
        // cas réel), le poll a déjà abandonné et personne ne détecte
        // jamais la transition réelle vers CONNECTED — la ligne "filet de
        // sécurité" (RUNNING_FLOWING) reste alors orpheline pour
        // toujours, sans jamais être remplacée par la vraie ligne finale.
        // Ici : si on revient dans le tab et que le registre est déjà
        // CONNECTED (livraison bel et bien terminée), on vérifie s'il
        // existe une ligne filet de sécurité encore marquée
        // RUNNING_FLOWING pour ce WO/serial — si oui, c'est le signe
        // qu'elle n'a jamais été finalisée, et on complète la sauvegarde
        // maintenant avec les vraies valeurs actuelles.
        if (st == DeliveryState.CONNECTED && !finalisationOrphelineTentee) {
            finalisationOrphelineTentee = true;
            safeBg(() -> tenterFinalisationLivraisonOrpheline());
        }
        return actif;
    }

    private void tenterFinalisationLivraisonOrpheline() {
        // ✅ RECONSTRUIT (4 sept 2026, demande Paul — "tu as dérogé du
        // processus de livraison... ne pas démarrer de livraison car la on
        // sait qu'il est en running_flowing") — trouvé, confirmé par log
        // réel : cette fonction finalisait IMMÉDIATEMENT sur un simple
        // CONNECTED, capturant un instantané (UI, puis cache mémoire, puis
        // lecture matérielle fraîche) au mauvais moment — le registre
        // repartait souvent en RUNNING_FLOWING juste après (même livraison
        // physique continue, cycle continue/protocole déjà documenté
        // ailleurs), rendant toute lecture prise à cet instant prématurée
        // et potentiellement fausse. Le vrai processus : sur une livraison
        // encore possiblement en cours, on ne finalise JAMAIS à la volée —
        // on reprend le VRAI suivi (pollJobUntilDone, déjà conçu pour ce cas
        // précis — "chemin de reprise après crash") avec le job_id/produit/
        // preset déjà connus (aucun scan) — et c'est LUI qui détectera la
        // vraie fin, stable, et appellera onDeliveryEnded() avec le vrai
        // tick final au bon moment — exactement comme pour une livraison
        // normale, jamais de finalisation prise à un instant arbitraire.
        try {
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbOrph =
                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow safetyNet;
            try {
                safetyNet = dbOrph.getRunningFlowingSafetyNet(currentWoNum, serialFromArgs);
            } finally {
                try { dbOrph.close(); } catch (Exception ignored) {}
            }
            if (safetyNet == null || safetyNet.jobId == null || safetyNet.jobId.isEmpty()) {
                return; // rien d'orphelin à reprendre
            }
            // FIX 13 nov 2026 (demande Paul — livraison 436 : le Bluetooth tombe pendant le débit, le preset est
            // atteint/dépassé, le registre termine seul ; au retour du BT le job n'existe plus en mémoire
            // ("Job unknown") et le suivi abandonnait pour toujours) : si le REGISTRE affirme que la livraison
            // est finie (preset atteint, livraison plus active), on finalise avec sa vraie lecture au lieu de
            // reprendre un suivi dont le job est inconnu.
            if (finaliserOrphelineSiRegistreTermine(safetyNet)) return;
            LogBus.api(node, "[FINALISATION-ORPHELINE] ligne filet de sécurité trouvée pour jobId="
                + safetyNet.jobId + " — reprise du vrai suivi (pas de finalisation à la volée)");
            if (!(getActivity() instanceof MainActivity)) return;
            MainActivity main = (MainActivity) getActivity();
            if (main.getDeepLinkHandler() == null) return;
            String macFin = (tabTransportKey != null) ? tabTransportKey.trim() : "";
            main.getDeepLinkHandler().pollJobUntilDonePublic(
                safetyNet.jobId, node, currentWoNum, currentWoIdGuid, serialFromArgs, macFin);
        } catch (Exception e) {
            android.util.Log.w("RegisterTabFragment", "tenterFinalisationLivraisonOrpheline ERR: " + e.getMessage());
        }
    }


    /**
     * FIX 13 nov 2026 — finalise une livraison orpheline (ligne RUNNING_FLOWING) quand le registre
     * lui-même indique qu'elle est terminée : bit « preset net/gross atteint » ET « livraison active » éteint.
     * Même lecture de confirmation (2 lectures net/gross) que FILET-CONNECTED. Retourne true si finalisée
     * ou déjà finalisée ailleurs ; false si le registre ne confirme pas la fin (le suivi normal reprend).
     */
    private boolean finaliserOrphelineSiRegistreTermine(
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow safetyNet) {
        try {
            DeliveryController c = controller;
            if (c == null || safetyNet == null) return false;
            int dc = c.getLastDelCode();
            if (dc == 0) {
                try { Thread.sleep(1500); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                dc = c.getLastDelCode();
            }
            boolean presetAtteint =
                (dc & com.pa.lcr.lcp.LcpLink.DC_NET_PRESET_REACHED) != 0
                || (dc & com.pa.lcr.lcp.LcpLink.DC_GROSS_PRESET_REACHED) != 0;
            boolean livraisonActive = (dc & com.pa.lcr.lcp.LcpLink.DC_DELIVERY_ACTIVE) != 0;
            if (!presetAtteint || livraisonActive) {
                LogBus.api(node, "[FINALISATION-ORPHELINE] registre ne confirme pas la fin (delCode=0x"
                    + Integer.toHexString(dc) + ") — reprise du suivi normal, jobId=" + safetyNet.jobId);
                return false;
            }
            double[] ng1 = c.readNetGrossFromHardware();
            try { Thread.sleep(400); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            double[] ng2 = c.readNetGrossFromHardware();
            if (ng2[0] < 0 && ng1[0] >= 0) ng2 = ng1;
            if (ng2[0] < 0) {
                LogBus.api(node, "[FINALISATION-ORPHELINE] lecture net/gross impossible — pas de finalisation, jobId=" + safetyNet.jobId);
                return false;
            }
            // Revérifie qu'une autre voie n'a pas finalisé entre-temps
            try {
                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbV =
                    new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                try {
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow rv = dbV.getByJobId(safetyNet.jobId);
                    if (rv != null && !com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING.equals(rv.syncStatus)) {
                        LogBus.api(node, "[FINALISATION-ORPHELINE] déjà finalisée ailleurs — jobId=" + safetyNet.jobId);
                        return true;
                    }
                } finally {
                    try { dbV.close(); } catch (Exception ignored) {}
                }
            } catch (Exception ignoredV) {}
            String ticket = c.api_readTicketNo23Frais();
            if (ticket == null || ticket.isEmpty()) ticket = lastKnownTicketNo;
            org.json.JSONObject res = new org.json.JSONObject();
            res.put("ticket_no", ticket != null ? ticket : "");
            res.put("sale_no", ticket != null ? ticket : "");
            res.put("fs_net_l", ng2[0]);
            res.put("fs_gross_l", ng2[1]);
            res.put("product_number", safetyNet.produitNo);
            res.put("preset_requested", safetyNet.presetL);
            // ✅ CORRIGÉ (17 nov 2026, demande Paul — 443 : « Retour au WO » a renvoyé le ticket 442) — trouvé, preuve BD du
            // 13 nov : cette finalisation n'écrivait ni start_utc ni end_utc (lignes vides, durée 0). getLatestForWo() trie
            // par end_utc : une ligne SANS end_utc passe pour « en cours » et se classe dernière → FieldService a été informé
            // de la livraison précédente (442). On pose maintenant l'heure de confirmation du registre comme fin (approximative,
            // signalée par end_utc_source) ; le début reste celui de la ligne d'armement s'il est connu.
            try {
                java.text.SimpleDateFormat isoUtc = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US);
                isoUtc.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
                res.put("end_utc", isoUtc.format(new java.util.Date()));
                res.put("end_utc_source", "lecture_registre_approx");
                if (safetyNet.startUtc != null && !safetyNet.startUtc.isEmpty()) res.put("start_utc", safetyNet.startUtc);
            } catch (Exception ignoredIso) {}
            org.json.JSONObject extra = new org.json.JSONObject();
            extra.put("result", res);
            extra.put("jobId", safetyNet.jobId);
            extra.put("preset_requested", safetyNet.presetL);
            MainActivity main = (MainActivity) getActivity();
            if (main == null) return false;
            String woN = (safetyNet.woNum != null && !safetyNet.woNum.isEmpty()) ? safetyNet.woNum : currentWoNum;
            String woG = (safetyNet.woIdGuid != null && !safetyNet.woIdGuid.isEmpty()) ? safetyNet.woIdGuid : currentWoIdGuid;
            main.onDeliveryEnded(woN, woG, extra.toString(), node, serialFromArgs,
                (tabTransportKey != null ? tabTransportKey.trim() : ""));
            LogBus.api(node, "[FINALISATION-ORPHELINE] finalisée par lecture du registre — jobId=" + safetyNet.jobId
                + " net=" + ng2[0] + " gross=" + ng2[1] + " (delCode=0x" + Integer.toHexString(dc) + ")");
            return true;
        } catch (Exception e) {
            android.util.Log.w("RegisterTabFragment", "finaliserOrphelineSiRegistreTermine ERR: " + e.getMessage());
            return false;
        }
    }

    private void tenterRecuperationRunningFlowing() {
        try {
            // ✅ CORRIGÉ (22 sept 2026, demande Paul — CI a révélé une
            // vraie erreur de PORTÉE (scope), pas juste un déséquilibre
            // d'accolades: déclarées ici, au niveau du try{} englobant
            // toute la fonction, pour rester visibles à la fois pour
            // l'assignation (dans le bloc if(matchJson!=null) plus bas)
            // et pour l'utilisation bien plus loin (ligne ~1385,
            // ~1443) — la déclaration précédente était imbriquée dans
            // ce même bloc if et sortait de portée dès sa fermeture.
            String produitDescriptionJson = "";
            String produitCodeJson = "";
            int produitTypeJson = -1;
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbRec =
                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow safetyNet;
            try {
                safetyNet = dbRec.getRunningFlowingSafetyNet(currentWoNum, serialFromArgs);
            } finally {
                try { dbRec.close(); } catch (Exception ignored) {}
            }
            // ✅ AJOUTÉ (28 août 2026, demande Paul — "si on arrive dans
            // une bd vierge il faut le récupérer dans le json avant le
            // running_flowing") — trouvé : cette recherche ne cherchait
            // QUE dans la BD locale — vide sur une BD vierge (réinstall).
            // Repli sur les fichiers JSON (survivent au réinstall) par
            // wo_num si la BD locale ne trouve rien.
            if (safetyNet == null || safetyNet.jobId == null || safetyNet.jobId.isEmpty()) {
                com.pa.lcr.lcp.storage.LocalDeliveryBackup.BackupMatch matchJson = null;
                // BD vierge : le n° de vente/ticket du registre identifie sans
                // ambiguïté le fichier JSON de départ de CETTE livraison.
                try {
                    String ticketReg = controller != null ? controller.api_readSaleNumberRaw() : null;
                    if (ticketReg != null && !ticketReg.trim().isEmpty() && !"0".equals(ticketReg.trim())) {
                        matchJson = com.pa.lcr.lcp.storage.LocalDeliveryBackup.findLatestByTicketNo(
                            requireContext(), ticketReg.trim());
                        LogBus.api(node, "[RECUP-RUNNING] recherche JSON par ticket du registre=" + ticketReg.trim()
                            + (matchJson != null ? " — trouvé" : " — aucun, repli wo/série"));
                    }
                } catch (Exception eTk) {
                    LogBus.api(node, "[RECUP-RUNNING] lecture ticket registre ERR (non-bloquant): " + eTk.getMessage());
                }
                if (matchJson == null && currentWoNum != null && !currentWoNum.isEmpty()) {
                    matchJson = com.pa.lcr.lcp.storage.LocalDeliveryBackup.findLatestRunningFlowingByWoNum(
                        requireContext(), currentWoNum);
                }
                // ✅ AJOUTÉ (18 sept 2026, demande Paul — "je n'ai pas le
                // fichier json de la fin de livraison" / preset/produit
                // jamais récupérés) — trouvé, confirmé par log réel
                // ("[RECUP-RUNNING] aucune ligne filet de sécurité
                // trouvée" alors que le fichier JSON existait bel et
                // bien) : sur une BD vraiment vide, lookupWoForTicket()
                // se saute lui-même dès que l'état est déjà
                // RUNNING_FLOWING ("livraison active, sauté") — currentWoNum
                // ne se remplit donc JAMAIS, empêchant la recherche
                // ci-dessus de même démarrer. #série+node, eux, sont
                // toujours connus dès la connexion au tab — repli ici si
                // la recherche par wo_num n'a rien donné.
                if (matchJson == null && serialFromArgs != null && !serialFromArgs.isEmpty()) {
                    matchJson = com.pa.lcr.lcp.storage.LocalDeliveryBackup.findLatestRunningFlowingBySerial(
                        requireContext(), serialFromArgs, node);
                }
                if (matchJson != null) {
                    org.json.JSONObject j = matchJson.json;
                    safetyNet = new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow();
                    safetyNet.jobId = j.optString("job_id", "");
                    safetyNet.woNum = j.optString("wo_num", "");
                    safetyNet.woIdGuid = j.optString("wo_id_guid", "");
                    safetyNet.stopid = j.optString("stopid", "");
                    safetyNet.productid = j.optString("productid", "");
                    safetyNet.serialId = j.optString("serial_id", "");
                    safetyNet.lcrnode = j.optInt("lcrnode", 0);
                    safetyNet.btmac = j.optString("btmac", "");
                    org.json.JSONObject payloadInterne = null;
                    try { payloadInterne = new org.json.JSONObject(j.optString("payload_complet", "{}")); } catch (Exception ignored) {}
                    if (payloadInterne != null) {
                        // ✅ CORRIGÉ (28 août 2026, demande Paul — "c'est pas
                        // suffisant élargi") — trouvé : le VRAI registre
                        // lui-même est incohérent selon le contexte —
                        // "active_product" (armement/nos propres
                        // constructions) VS "result.product_number" (vraie
                        // fin normale, onDeliveryEnded/extraJson) pour le
                        // produit; "preset_requested" VS "preset_net_l"
                        // pour le preset (confirmé dans DeliveryController.
                        // java lui-même, deux endroits différents, deux
                        // noms différents). Vérifie maintenant TOUTES les
                        // variantes en repli, peu importe la source réelle
                        // du payload_complet — via la fonction utilitaire
                        // partagée (optFirstInt/optFirstDouble).
                        safetyNet.produitNo = com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.optFirstInt(
                            payloadInterne, 0, "active_product", "product_number");
                        safetyNet.presetL = com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.optFirstDouble(
                            payloadInterne, 0.0, "preset_requested", "preset_net_l");
                        // Ces trois champs sont déjà présents dans
                        // payload_complet (confirmé dans tous les
                        // fichiers JSON de ce soir) — repli utilisé plus
                        // bas SEULEMENT si RegisterProductStore (le cache
                        // local) ne connaît pas encore ce produit
                        // (ligneTrouvee == null, ex. BD vierge) — jamais
                        // prioritaire sur la recherche locale déjà
                        // existante.
                        produitDescriptionJson = payloadInterne.optString("active_product_description", "");
                        produitCodeJson = payloadInterne.optString("active_product_code", "");
                        produitTypeJson = payloadInterne.optInt("active_product_type", -1);
                    }
                    LogBus.api(node, "[RECUP-RUNNING] filet de sécurité retrouvé dans le JSON (BD locale vide) — jobId=" + safetyNet.jobId);
                    // Réinsère en BD locale immédiatement, pour que les
                    // prochains passages retrouvent la ligne directement.
                    try {
                        android.content.ContentValues cvReinsert = new android.content.ContentValues();
                        cvReinsert.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_JOB_ID, safetyNet.jobId);
                        cvReinsert.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_WO_NUM, safetyNet.woNum);
                        cvReinsert.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_WO_ID_GUID, safetyNet.woIdGuid);
                        cvReinsert.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_STOPID, safetyNet.stopid);
                        cvReinsert.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_PRODUCTID, safetyNet.productid);
                        cvReinsert.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SERIAL_ID, safetyNet.serialId);
                        cvReinsert.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_LCRNODE, safetyNet.lcrnode);
                        cvReinsert.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_BTMAC, safetyNet.btmac);
                        cvReinsert.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_PRODUIT_NO, safetyNet.produitNo);
                        cvReinsert.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_PRESET_L, safetyNet.presetL);
                        cvReinsert.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_NET_L, 0.0);
                        cvReinsert.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_GROSS_L, 0.0);
                        cvReinsert.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TYPE,
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_ORIGINAL);
                        cvReinsert.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_STOP_TYPE, "RUNNING_FLOWING");
                        cvReinsert.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SYNC_STATUS,
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING);
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbReinsert =
                            new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                        try {
                            dbReinsert.upsertByJobId(cvReinsert);
                        } finally {
                            try { dbReinsert.close(); } catch (Exception ignored) {}
                        }
                    } catch (Exception e) {
                        LogBus.api(node, "[RECUP-RUNNING] réinsertion BD locale ERR (non-bloquant): " + e.getMessage());
                    }
                }
            }
            // La ligne peut venir de la BD locale (réinsérée par un passage précédent, SANS description de produit) :
            // complète alors produit (description/code/type) et preset depuis le JSON de départ de livraison.
            if (safetyNet != null && safetyNet.jobId != null && !safetyNet.jobId.isEmpty()
                    && produitDescriptionJson.isEmpty() && produitCodeJson.isEmpty()) {
                try {
                    com.pa.lcr.lcp.storage.LocalDeliveryBackup.BackupMatch mj = null;
                    if (safetyNet.woNum != null && !safetyNet.woNum.isEmpty())
                        mj = com.pa.lcr.lcp.storage.LocalDeliveryBackup.findLatestRunningFlowingByWoNum(requireContext(), safetyNet.woNum);
                    if (mj == null && serialFromArgs != null && !serialFromArgs.isEmpty())
                        mj = com.pa.lcr.lcp.storage.LocalDeliveryBackup.findLatestRunningFlowingBySerial(requireContext(), serialFromArgs, node);
                    if (mj != null && safetyNet.jobId.equals(mj.json.optString("job_id", safetyNet.jobId))) {
                        org.json.JSONObject pi = new org.json.JSONObject(mj.json.optString("payload_complet", "{}"));
                        produitDescriptionJson = pi.optString("active_product_description", "");
                        produitCodeJson = pi.optString("active_product_code", "");
                        produitTypeJson = pi.optInt("active_product_type", -1);
                        if (safetyNet.presetL <= 0) safetyNet.presetL = com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.optFirstDouble(
                            pi, 0.0, "preset_requested", "preset_net_l");
                        if (safetyNet.produitNo <= 0) safetyNet.produitNo = com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.optFirstInt(
                            pi, 0, "active_product", "product_number");
                        LogBus.api(node, "[RECUP-RUNNING] description produit complétée depuis le JSON — " + produitDescriptionJson);
                    }
                } catch (Exception eCompl) {
                    LogBus.api(node, "[RECUP-RUNNING] complément produit depuis JSON ERR (non-bloquant): " + eCompl.getMessage());
                }
            }
            if (safetyNet == null || safetyNet.jobId == null || safetyNet.jobId.isEmpty()) {
                LogBus.api(node, "[RECUP-RUNNING] aucune ligne filet de sécurité trouvée — rien à mettre à jour");
                // Nouvel essai (permission accordée après coup, fichier apparu…) : toutes les 30 s,
                // 10 fois au plus, seulement tant que la livraison est active et que le WO est inconnu.
                if (recuperationRetries++ < 10) {
                    ui.postDelayed(() -> {
                        try {
                            DeliveryState stRetry = controller != null ? controller.getState() : null;
                            boolean actif = stRetry == DeliveryState.RUNNING_FLOWING || stRetry == DeliveryState.RUNNING_PAUSED;
                            if (isAdded() && actif && (currentWoNum == null || currentWoNum.isEmpty())) {
                                safeBg(() -> tenterRecuperationRunningFlowing());
                            }
                        } catch (Exception ignored) {}
                    }, 30_000L);
                }
                return;
            }
            // ✅ AJOUTÉ (21 sept 2026, demande Paul — "pourquoi je n'ai
            // pas le bouton bleu pour retourner au bon de livraison WO")
            // — trouvé, confirmé par log réel : currentWoNum n'était
            // JAMAIS réécrit ici, même quand la reprise réussissait (BD
            // ou JSON) — getRunningFlowingSafetyNet() exige d'ailleurs
            // currentWoNum EN ENTRÉE, alors que c'est précisément ce qui
            // manque. BTN-RETOUR-WO exige currentWoNum non vide pour
            // même essayer de s'afficher — sans cette ligne, le bouton
            // reste caché pour le reste de la session, même après une
            // reprise par ailleurs réussie.
            if (safetyNet.woNum != null && !safetyNet.woNum.isEmpty()) {
                currentWoNum = safetyNet.woNum;
                LogBus.api(node, "[RECUP-RUNNING] currentWoNum rempli depuis la reprise — wo=" + currentWoNum);
                // « Déjà livré » : relu une fois (forcé) malgré la livraison active, après
                // que la restauration auto des JSON ait eu le temps de remplir la BD.
                ui.postDelayed(() -> { try { rafraichirCumulWo(true); } catch (Exception ignored) {} }, 2500);
                // Internet présent : rapatrie aussi les livraisons déjà complétées de ce WO depuis Dataverse
                // (fil séparé : ne retient jamais le fil bg partagé, ne touche ni le registre ni le débit).
                tirerLivraisonsDuWoDepuisDataverse(currentWoNum);
            }
            // ✅ RECONSTRUIT (2 sept 2026, en revoyant tout le processus
            // de livraison comme demandé) — trouvé une vraie incohérence
            // dans ma première correction : la vieille ligne
            // (api_readTicketNo23Frais(), avec son repli horodatage
            // interne) n'avait jamais été retirée, seulement patchée
            // par-dessus. Vraie règle complète appliquée ici :
            // - impression pas obligatoire → sale_number = ticket_number,
            //   directement.
            // - impression obligatoire → la récupération diffère de
            //   l'armement : la livraison POURRAIT déjà être terminée
            //   (crash après la vraie fin, avant finalisation) — tenter
            //   une lecture BRUTE du vrai champ #23 (sans repli) ; si
            //   réellement non-zéro, l'impression a eu lieu, on le garde.
            //   Si toujours zéro (livraison encore en cours), rester
            //   explicitement vide — pas de faux repli horodatage.
            String ticketFrais = "";
            if (controller != null) {
                try {
                    boolean impressionObligatoireRec = !controller.api_isTicketRequiredNeverPrint();
                    if (!impressionObligatoireRec) {
                        String saleFallbackRec = controller.api_readSaleNumberRaw();
                        if (saleFallbackRec != null && !saleFallbackRec.trim().isEmpty() && !"0".equals(saleFallbackRec.trim())) {
                            ticketFrais = saleFallbackRec.trim();
                            LogBus.api(node, "[RECUP-RUNNING] impression non obligatoire — sale_number utilisé comme ticket_number=" + ticketFrais);
                        }
                    } else {
                        String ticketRawRec = controller.api_readTicketNumberRaw();
                        if (ticketRawRec != null && !ticketRawRec.trim().isEmpty() && !"0".equals(ticketRawRec.trim())) {
                            ticketFrais = ticketRawRec.trim();
                            LogBus.api(node, "[RECUP-RUNNING] impression obligatoire — vrai ticket déjà imprimé=" + ticketFrais);
                        } else {
                            LogBus.api(node, "[RECUP-RUNNING] impression obligatoire — pas encore imprimé, ticket reste vide");
                        }
                    }
                } catch (Exception eRecRule) {
                    LogBus.api(node, "[RECUP-RUNNING] vérification règle ticket ERR (non-bloquant): " + eRecRule.getMessage());
                }
            }
            double netFrais = parseDisplayNet();
            double grossFrais = parseDisplayGross();
            // ✅ CORRIGÉ (28 août 2026, demande Paul — "le registre est
            // toujours en running_flowing donc pas disponible pour
            // autre chose, il faut juste reconstruire le ticket") — ne
            // lit plus l'écran (getPendingProduct()/edtPreset, qui
            // pourraient être vides/par défaut si aucun scan n'a jamais
            // réussi sur ce tab précis) — utilise directement produit/
            // preset déjà enregistrés dans safetyNet, écrits À
            // L'ARMEMENT quand le registre était libre pour un vrai
            // scan. Aucune tentative de communication avec le registre
            // ici — pure reconstruction depuis l'existant.
            int produitFrais = safetyNet.produitNo > 0 ? safetyNet.produitNo : getPendingProduct();
            double presetFrais = safetyNet.presetL > 0 ? safetyNet.presetL : 0;
            // ✅ AJOUTÉ (28 août 2026, demande Paul — "je veux le produit
            // du ticket avec le type de produit, le code de produit
            // aussi") — recherche la ligne complète (description, code,
            // type) via RegisterProductStore — une lecture LOCALE (notre
            // propre cache SQLite, déjà rempli par le scan fait à
            // l'armement), jamais une communication avec le registre
            // lui-même.
            String produitDescription = "";
            String produitCode = "";
            int produitType = -1;
            com.pa.lcr.lcp.storage.RegisterProductStore.Row ligneTrouvee = null;
            try {
                com.pa.lcr.lcp.storage.RegisterProductStore prodStore =
                    new com.pa.lcr.lcp.storage.RegisterProductStore(requireContext());
                java.util.List<com.pa.lcr.lcp.storage.RegisterProductStore.Row> lignes =
                    prodStore.getAll(serialFromArgs, node);
                if (lignes.isEmpty()) lignes = prodStore.getAll(serialFromArgs);
                for (com.pa.lcr.lcp.storage.RegisterProductStore.Row ligne : lignes) {
                    if (ligne.noteIdx == produitFrais) {
                        produitDescription = ligne.description;
                        produitCode = ligne.productCode;
                        produitType = ligne.productType;
                        ligneTrouvee = ligne;
                        break;
                    }
                }
            } catch (Exception e) {
                LogBus.api(node, "[RECUP-RUNNING] recherche produit (description/code/type) ERR (non-bloquant): " + e.getMessage());
            }
            // ✅ AJOUTÉ (28 août 2026, demande Paul — "il faut que dans le
            // ui on voit la vrai slot et le vrai nom tel que nous
            // l'avions au départ") — jusqu'ici, cette fonction écrivait
            // en BD/JSON mais n'appliquait JAMAIS le produit/preset
            // retrouvé à l'écran lui-même — le livreur aurait continué
            // de voir un défaut/rien, même avec les bonnes données en
            // arrière-plan. Applique maintenant à l'écran, sur le thread
            // UI, même format déjà établi ailleurs (toSpinnerLabel()).
            final com.pa.lcr.lcp.storage.RegisterProductStore.Row ligneFinale = ligneTrouvee;
            final int produitFraisFinal = produitFrais;
            final double presetFraisFinal = presetFrais;
            final String produitDescriptionJsonFinal = produitDescriptionJson;
            final String produitCodeJsonFinal = produitCodeJson;
            final int produitTypeJsonFinal = produitTypeJson;
            ui.post(() -> {
                try {
                    if (spnProduct != null) {
                        String label;
                        if (ligneFinale != null) {
                            label = ligneFinale.toSpinnerLabel();
                        } else if (!produitDescriptionJsonFinal.isEmpty() || !produitCodeJsonFinal.isEmpty()) {
                            // ✅ AJOUTÉ (21 sept 2026, demande Paul) —
                            // RegisterProductStore ne connaît pas ce
                            // produit (BD vierge) — repli sur ce qui est
                            // déjà dans le JSON, même format que le repli
                            // existant ailleurs dans ce fichier (desc +
                            // code + type), au lieu du chiffre brut.
                            StringBuilder sbLabel = new StringBuilder(String.valueOf(produitFraisFinal));
                            if (!produitDescriptionJsonFinal.isEmpty()) sbLabel.append(" - ").append(produitDescriptionJsonFinal);
                            if (!produitCodeJsonFinal.isEmpty()) sbLabel.append(" (").append(produitCodeJsonFinal).append(")");
                            if (produitTypeJsonFinal >= 0) sbLabel.append(" [").append(com.pa.lcr.lcp.LcpLink.decodeProductType(produitTypeJsonFinal)).append("]");
                            label = sbLabel.toString();
                        } else {
                            label = String.valueOf(produitFraisFinal);
                        }
                        spnProduct.setText(label, false);
                    }
                    // Livraison récupérée : le preset du départ de livraison (JSON) fait foi —
                    // la valeur affichée avant la récupération n'est qu'un défaut de l'écran.
                    if (edtPreset != null && presetFraisFinal > 0) {
                        String avant = edtPreset.getText() != null ? edtPreset.getText().toString().trim() : "";
                        edtPreset.setText(String.valueOf(presetFraisFinal));
                        LogBus.api(node, "[RECUP-RUNNING] preset restauré depuis le JSON=" + presetFraisFinal
                            + " (affiché avant: " + (avant.isEmpty() ? "vide" : avant) + ")");
                    }
                    initValidatedProductIdx = produitFraisFinal - 1;
                    // ✅ CORRIGÉ (9 sept 2026, demande Paul — capture d'écran
                    // confirmant "1" affiché au lieu de "1 - PROPANE (prod1)
                    // [Aucun]") — trouvé, avec certitude : ce chemin
                    // verrouillait produitDejaResoluPourCetteSession=true
                    // même quand ligneFinale était null (RegisterProductStore
                    // ne connaissait pas encore ce produit à ce moment précis)
                    // — affichant alors le CHIFFRE BRUT ("1") comme libellé,
                    // puis bloquant pour toujours (règle du 26 août : "jamais
                    // revalider à chaque ticket") toute future résolution
                    // réelle, même quand le vrai scan trouvait PROPANE
                    // quelques secondes plus tard. Ne verrouille maintenant
                    // que si une vraie description existe — le chiffre brut
                    // reste affiché temporairement, sans jamais bloquer le
                    // vrai scan qui doit encore suivre.
                    if (ligneFinale != null || !produitDescriptionJsonFinal.isEmpty() || !produitCodeJsonFinal.isEmpty()) {
                        produitDejaResoluPourCetteSession = true;
                    } else {
                        LogBus.api(node, "[PRODUIT-CACHE] récupération — affiché chiffre brut (pas encore de description), "
                                + "PAS verrouillé — le vrai scan pourra encore affiner");
                    }
                } catch (Exception e) {
                    android.util.Log.w("RegisterTabFragment", "Application produit/preset à l'écran (récupération) ERR: " + e.getMessage());
                }
            });
            // ✅ AJOUTÉ (21 sept 2026, demande Paul) — même repli qu'à
            // l'écran : si RegisterProductStore n'a rien donné, utilise
            // ce qui est déjà dans le JSON plutôt que d'écrire des
            // champs vides en BD.
            String produitDescriptionPourBd = !produitDescription.isEmpty() ? produitDescription : produitDescriptionJson;
            String produitCodePourBd = !produitCode.isEmpty() ? produitCode : produitCodeJson;
            int produitTypePourBd = produitType >= 0 ? produitType : produitTypeJson;
            android.content.ContentValues cvRec =
                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.construireLivraisonComplete(
                    safetyNet.jobId, safetyNet.woNum, safetyNet.woIdGuid, ticketFrais, ticketFrais,
                    netFrais, grossFrais, safetyNet.serialId, safetyNet.lcrnode, safetyNet.btmac,
                    produitFrais, produitDescriptionPourBd, produitCodePourBd, produitTypePourBd, presetFrais,
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_ORIGINAL,
                    "RUNNING_FLOWING",
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING,
                    "{\"status\":\"RUNNING_FLOWING\",\"job_id\":\"" + safetyNet.jobId + "\",\"recovered\":true}",
                    safetyNet.stopid, safetyNet.productid);
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbRec2 =
                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
            try {
                dbRec2.upsertByJobId(cvRec);
            } finally {
                try { dbRec2.close(); } catch (Exception ignored) {}
            }
            LogBus.api(node, "[RECUP-RUNNING] filet de sécurité mis à jour — jobId=" + safetyNet.jobId
                + " ticket=" + ticketFrais + " net=" + netFrais + " gross=" + grossFrais
                + " produit=" + produitFrais + " preset=" + presetFrais);

            try {
                org.json.JSONObject backupPayloadRec =
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.construireJsonLivraisonComplet(
                        safetyNet.jobId, safetyNet.woNum, safetyNet.woIdGuid, ticketFrais, ticketFrais,
                        netFrais, grossFrais, safetyNet.serialId, safetyNet.lcrnode, safetyNet.btmac,
                        produitFrais, produitDescription, produitCode, produitType, presetFrais,
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_ORIGINAL,
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING,
                        "{\"status\":\"RUNNING_FLOWING\",\"job_id\":\"" + safetyNet.jobId + "\",\"recovered\":true}",
                        safetyNet.stopid != null ? safetyNet.stopid : "", safetyNet.productid != null ? safetyNet.productid : "");
                com.pa.lcr.lcp.storage.LocalDeliveryBackup.backupDeliveryAsync(
                    requireContext().getApplicationContext(), safetyNet.woNum, safetyNet.jobId, backupPayloadRec);
            } catch (Exception e) {
                LogBus.api(node, "[RECUP-RUNNING] backup JSON ERR (non-bloquant): " + e.getMessage());
            }
        } catch (Exception e) {
            android.util.Log.w("RegisterTabFragment", "tenterRecuperationRunningFlowing ERR: " + e.getMessage());
        }
    }

    private final java.util.concurrent.atomic.AtomicBoolean pullWoDataverseEnCours = new java.util.concurrent.atomic.AtomicBoolean(false);

    /** « Déjà livré » d'un WO sur BD vierge : toutes ses transactions Dataverse, puis relecture du cumul. */
    private void tirerLivraisonsDuWoDepuisDataverse(final String woNum) {
        if (woNum == null || woNum.isEmpty()) return;
        final String serialId = (serialFromArgs != null && !serialFromArgs.trim().isEmpty()) ? serialFromArgs.trim() : null;
        if (serialId == null || !pullWoDataverseEnCours.compareAndSet(false, true)) return;
        final android.content.Context appCtx = requireContext().getApplicationContext();
        new Thread(() -> {
            try {
                com.pa.lcrdemo.auth.MsalTokenProvider.MSAL_SERIAL_LOCK.acquire();
                try {
                    com.pa.lcrdemo.auth.MsalTokenProvider msal = new com.pa.lcrdemo.auth.MsalTokenProvider(appCtx);
                    final String[] tok = {null};
                    final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                    msal.init(new com.pa.lcrdemo.auth.MsalTokenProvider.InitCallback() {
                        @Override public void onReady() {
                            msal.acquireTokenSilentFromWorker(new com.pa.lcrdemo.auth.MsalTokenProvider.TokenCallback() {
                                @Override public void onSuccess(String token) { tok[0] = token; latch.countDown(); }
                                @Override public void onError(Exception e) { latch.countDown(); }
                            });
                        }
                        @Override public void onError(Exception e) { latch.countDown(); }
                    });
                    latch.await(8, java.util.concurrent.TimeUnit.SECONDS);
                    if (tok[0] == null) {
                        LogBus.api(node, "[DEJA-LIVRE] Dataverse indisponible (pas de token / hors ligne) — cumul local seulement");
                        return;
                    }
                    int n = com.pa.lcrdemo.dataverse.LcrDeliverySync.pullAllDeliveriesForWorkOrder(appCtx, tok[0], woNum, serialId);
                    LogBus.api(node, "[DEJA-LIVRE] wo=" + woNum + " — " + n + " transaction(s) rapatriée(s) depuis Dataverse");
                } finally {
                    com.pa.lcrdemo.auth.MsalTokenProvider.MSAL_SERIAL_LOCK.release();
                }
                ui.post(() -> { try { rafraichirCumulWo(true); } catch (Exception ignored) {} });
            } catch (Exception e) {
                LogBus.api(node, "[DEJA-LIVRE] pull Dataverse ERR (non-bloquant): " + safeMsg(e));
            } finally {
                pullWoDataverseEnCours.set(false);
            }
        }, "DejaLivreDataverse").start();
    }

    private void runInitSequence() {
        if (!initSequenceRunning.compareAndSet(false, true)) {
            // ✅ CORRIGÉ (26 août 2026, demande Paul — traçage du scan qui ne
            // se déclenche jamais) — android.util.Log va au logcat SEULEMENT,
            // invisible dans les exports Support. Si initSequenceRunning
            // reste coincé à true (bug ailleurs, ou double appel rapproché),
            // ce garde ignorait TOUT silencieusement, sans jamais apparaître
            // dans un log_bus_event.
            LogBus.api(node, "[INIT] runInitSequence: déjà en cours (initSequenceRunning bloqué à true) — appel ignoré");
            // ✅ AJOUTÉ (14 sept 2026, demande Paul — le correctif du
            // debounce dans upsertRegisterTabFromScan() n'a pas réglé la
            // double activation) — confirmé par un deuxième test avec
            // nouveau_7.txt montrant encore 2 "déjà en cours" — même
            // technique que celle qui a trouvé le doublon
            // upsertRegisterTabFromScan() la dernière fois : capturer la
            // pile d'appel de CE deuxième (ou troisième) déclenchement
            // ignoré, pour savoir avec certitude qui rappelle
            // runInitSequence() si près du premier, au lieu de deviner
            // encore une source qui s'avère fausse.
            android.util.Log.i("InitSeq", "runInitSequence: déjà en cours, appel ignoré\n"
                + android.util.Log.getStackTraceString(new Exception("stacktrace-only")));
            return;
        }
        LogBus.api(node, "[INIT] runInitSequence: démarrage");
        // ⚠️ CORRECTIF DU 26 AOÛT PRÉCÉDENT INFIRMÉ PAR LOG RÉEL — le même
        // blocage se reproduit identique malgré le catch RejectedExecutionException.
        // Instrumentation temporaire ci-dessous : horodatage précis autour de
        // bg.execute() ET du vrai finally, pour savoir avec certitude COMBIEN
        // de temps la tentative met réellement, plutôt que de re-théoriser.
        final long initStartMs = System.currentTimeMillis();
        try {
            LogBus.api(node, "[INIT-TIMING] avant bg.execute() — t=0ms");
            bg.execute(() -> {
          LogBus.api(node, "[INIT-TIMING] tâche démarrée réellement — +" + (System.currentTimeMillis() - initStartMs) + "ms");
          produitSectionAtteinte = false;
          try {
            // 1) REGISTRE — connecté, accessible. Dépendance : rien après ne
            // doit avancer si ça échoue (pas de allowDegraded).
            boolean registreOk = runSectionWithRetry(InitSection.REGISTRE, 1, false, () -> {
                if (controller == null) return false;
                controller.requestStatus();
                // ✅ CORRIGÉ (24 août 2026, demande Paul — "il arrête à lcr
                // node et #série" — trouvé le VRAI bug, même famille que
                // celui de PRODUIT corrigé plus tôt aujourd'hui, mais ici
                // bien pire : cette section a allowDegraded=false, donc
                // "if (!registreOk) return;" juste en dessous coupait TOUTE
                // la séquence (PRODUIT/PRESET/LIVE/TICKET ne tournaient
                // JAMAIS) si le registre se stabilisait sur IDLE plutôt que
                // littéralement CONNECTED. Élargi pour accepter IDLE aussi.
                com.pa.lcr.lcp.DeliveryState stReg = controller.getState();
                return stReg == DeliveryState.CONNECTED
                        || stReg == DeliveryState.IDLE
                        || stReg == DeliveryState.RUNNING_FLOWING
                        || stReg == DeliveryState.RUNNING_PAUSED;
            });
            if (!registreOk) return; // dépendance dure : le reste ne peut pas continuer

            // ✅ AJOUTÉ (14 sept 2026, demande Paul — "je n'ai pas le
            // running_flowing et je n'ai pas la livraison complétée.
            // pourquoi" — confirmé par le registre lui-même : SaleNumber
            // avancé à 233 (s'incrémente au DÉBUT d'une livraison, Champ
            // #22 du PDF LCP) et delCode identique au motif d'une vraie
            // fin (928/0x03A0, même valeur que le JSON déjà synchronisé
            // du ticket précédent) — une livraison a donc vraiment
            // démarré ET terminé pendant que l'app était totalement
            // absente) — trouvé, en éliminant un par un les trois filets
            // existants : le suivi en direct (pollJobUntilDone) exige que
            // l'app tourne pendant toute la livraison ; RECUP-RUNNING
            // exige que l'état soit ENCORE RUNNING_FLOWING au retour ;
            // FILET-CONNECTED exige une ligne BD locale déjà écrite à
            // l'armement. Aucun des trois ne couvre le cas où l'app était
            // absente du début à la fin ET que la BD locale (réinstall)
            // ne garde aucune trace. 4e filet : reconstruction à froid,
            // directement depuis l'état matériel du registre, sans
            // dépendre ni d'un historique de poll ni d'une ligne BD
            // préexistante.
            try { reconstructionAFroidSiLivraisonOrphelinneSurRegistre(); } catch (Exception ignoredFroid) {
                LogBus.api(node, "[RECONSTRUCTION-FROID] ERR (non-bloquant): " + ignoredFroid.getMessage());
            }

            // ✅ AJOUTÉ (26 août 2026, demande Paul — "tu t'appropies tout le
            // processus... lorsque la livraison est démarrée, il ne doit
            // avoir aucun processus qui empêche la lecture du registre") —
            // l'état n'était vérifié qu'À L'ENTRÉE de la séquence. Si une
            // livraison démarre PENDANT que les ~7-10s de la séquence
            // tournent déjà (confirmé par log réel : RUNNING_FLOWING a
            // démarré en plein milieu), rien n'arrêtait la suite — chaque
            // section continuait jusqu'au bout, en concurrence avec le
            // tick fraîchement démarré. Vérifiée maintenant AUSSI entre
            // chaque section, pas juste au départ.
            // ✅ CORRIGÉ (28 août 2026, demande Paul — "pourquoi je n'ai pas
            // la validation du produit avant que je retombe sur
            // running_flowing... on est supposé l'avoir dans le json le
            // produit pourquoi je ne l'ai pas") — trouvé : cette garde
            // sautait TOUJOURS l'étape PRODUIT dès qu'une livraison était
            // active (RUNNING_FLOWING inclus) — y compris en reprise après
            // crash sur une BD vierge, où le scan n'a JAMAIS eu la chance
            // de se produire. Le produit n'était donc jamais vérifié ni
            // capturé dans le JSON de récupération, dans exactement le
            // scénario où c'est le plus critique. Ne saute maintenant que
            // si le scan a DÉJÀ été fait au moins une fois cette session
            // (produitVerificationTerminee) — préserve la protection
            // d'origine contre la contention avec le tick (13 août) pour
            // une livraison qui continue normalement, tout en laissant le
            // scan s'exécuter la toute première fois, même en reprise.
            boolean livraisonActiveApresRegistre = etatLivraisonActiveDetecte("runInitSequence (après REGISTRE)");
            if (produitVerificationTerminee && livraisonActiveApresRegistre) return;

            // 2) PRODUIT — scan, puis VALIDATION contre le deep link (s'il y
            // en a un), sinon défaut = produit 1 (index 0). Dégradé possible
            // : si la validation échoue 3 fois, on utilise le défaut et on
            // continue — ne bloque jamais l'armement à lui seul.
            // ✅ AJOUTÉ (26 août 2026, demande Paul — "s'il arrive de
            // deeplink il applique son produit et valide aussi si le
            // produit est bien présent dans la liste de produit déjà
            // scanné, si non il annule la livraison") — capturé HORS de la
            // lambda de retry, pour évaluer seulement APRÈS les 3
            // tentatives (pas à chaque essai individuel, certains peuvent
            // échouer transitoirement avant de réussir).
            final boolean[] produitDeepLinkDemandeMaisIntrouvable = {false};
            final String produitDeepLinkPourAnnulation = (getArguments() != null) ? getArguments().getString("produit") : null;
            // ✅ AJOUTÉ (14 oct 2026, demande Paul) — pour un vrai deep link
            // avec produit précis attendu : repartir à zéro. Avant, la
            // valeur de la livraison PRÉCÉDENTE (initValidatedProductIdx) et
            // une ancienne raison de mismatch survivaient, masquant un
            // produit non retrouvé cette fois-ci (armement sur un produit
            // périmé) ou bloquant à tort.
            final String guidDebutProduit = currentWoIdGuid;
            if (guidDebutProduit != null && !guidDebutProduit.isEmpty()
                    && produitDeepLinkPourAnnulation != null && !produitDeepLinkPourAnnulation.trim().isEmpty()) {
                initValidatedProductIdx = null;
                produitDeepLinkIntrouvableRaison = null;
            }
            runSectionWithRetry(InitSection.PRODUIT, 2, true, () -> {
                // ✅ CORRIGÉ (28 août 2026, demande Paul — "chaque point
                // doit donner sa confirmation avant de passer au
                // suivant") — attend vraiment la décision RAPIDE
                // (cache local ou LcrDeliveryStatusDb) avant de
                // continuer vers resolveProduct() plus bas, qui en
                // dépend directement (les deux lisent le MÊME
                // RegisterProductStore). Ne bloque jamais sur un scan
                // matériel complet si celui-ci a dû être déclenché —
                // seulement sur la décision de LE déclencher ou non.
                java.util.concurrent.CountDownLatch scanDone =
                        new java.util.concurrent.CountDownLatch(1);
                autoScanProduitsSiNecessaire(scanDone);
                try {
                    // ✅ CORRIGÉ (9 sept 2026, demande Paul — "aucun scan
                    // en arrivant de deeplink, le processus n'a pas été
                    // respecté") — trouvé, avec certitude : le check
                    // preset ajouté ce soir (3 réessais, jusqu'à ~2.4s)
                    // tourne AVANT même le début de cette séquence
                    // d'armement, grugeant systématiquement le temps réel
                    // disponible pour le vrai scan matériel. 3s → 5s pour
                    // compenser — le scan a maintenant une vraie chance
                    // de vraiment répondre, pas juste 3s amputées d'avance.
                    boolean confirme = scanDone.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    if (!confirme) {
                        LogBus.api(node, "[INIT] PRODUIT — autoScanProduitsSiNecessaire() pas confirmé après 5s, on continue quand même");
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                String serial = serialFromArgs;
                String produitDeepLink = (getArguments() != null) ? getArguments().getString("produit") : null;
                com.pa.lcr.lcp.storage.RegisterProductStore.Row resolved = null;
                if (serial != null && !serial.trim().isEmpty()) {
                    com.pa.lcr.lcp.storage.RegisterProductStore store =
                            new com.pa.lcr.lcp.storage.RegisterProductStore(requireContext());
                    try {
                        resolved = store.resolveProduct(serial, null, produitDeepLink);
                        // ✅ FIX (14 août 2026, demande Paul — "le scan produit
                        // est important") — resolveProduct() ne fait qu'une
                        // comparaison de texte exacte (insensible à la casse,
                        // déjà le cas via norm()) entre le nom du deep link et
                        // la description stockée. Si la description réelle du
                        // registre n'est pas littéralement "propane" (un code,
                        // un libellé différent), ça échoue même si le produit
                        // EST du propane. findPropaneNoteIdx() existe
                        // justement pour ce cas — il utilise le flag isPropane
                        // (déterminé autrement lors du scan), pas le texte.
                        // Utilisé en repli quand le nom du deep link mentionne
                        // le propane et que la correspondance textuelle a
                        // échoué.
                        if (resolved == null && produitDeepLink != null
                                && produitDeepLink.trim().toLowerCase(java.util.Locale.ROOT).contains("propane")) {
                            int propaneIdx = store.findPropaneNoteIdx(serial);
                            if (propaneIdx >= 0) resolved = store.findByNoteIdx(serial, propaneIdx);
                        }
                    } catch (Exception ignored) {
                    } finally {
                        try { store.close(); } catch (Exception ignored) {}
                    }
                }
                // ✅ AJOUTÉ (26 août 2026) — ne défaut vers "produit 1" QUE
                // si aucun produit précis n'était attendu (pas de deep
                // link). Si le deep link attendait un produit précis et
                // qu'il n'est trouvé dans AUCUNE des 3 tentatives, on
                // n'accepte plus silencieusement un défaut — voir
                // évaluation finale juste après runSectionWithRetry.
                if (resolved != null) {
                    // ✅ CORRIGÉ (2 sept 2026, demande Paul — "quand on
                    // demande de valider le produit demandé vs ce que le
                    // registre a comme produit tu fais quoi") — trouvé :
                    // initValidatedProductIdx est explicitement 0-indexée
                    // (voir sa déclaration, "0 = produit 1"), mais
                    // resolved.noteIdx est 1-indexé (idx+1, confirmé dans
                    // LcpLink.java) — assignation directe sans conversion,
                    // décalant TOUJOURS d'un cran la vraie comparaison
                    // produit demandé vs produit trouvé.
                    initValidatedProductIdx = resolved.noteIdx - 1;
                    initValidatedProductRow = resolved; // ✅ AJOUTÉ (25 sept 2026) — le Row complet, même instant
                } else if (produitDeepLink == null || produitDeepLink.trim().isEmpty()) {
                    initValidatedProductIdx = 0; // défaut produit 1 — légitime, aucune attente précise
                }
                return resolved != null; // false => tentera encore, puis dégradé (défaut déjà posé si pas de deep link)
            });
            // ✅ AJOUTÉ (26 août 2026) — évaluation finale, après les 3
            // tentatives : un produit était attendu du deep link et jamais
            // trouvé parmi les produits déjà scannés — annulation requise,
            // pas un défaut silencieux.
            if (produitDeepLinkPourAnnulation != null && !produitDeepLinkPourAnnulation.trim().isEmpty()
                    && initValidatedProductIdx == null) {
                produitDeepLinkDemandeMaisIntrouvable[0] = true;
                produitDeepLinkIntrouvableRaison = "Produit attendu (\"" + produitDeepLinkPourAnnulation
                        + "\") introuvable dans la liste des produits déjà scannés du registre";
                LogBus.api(node, "[PRODUIT] ANNULATION — " + produitDeepLinkIntrouvableRaison);
            }
            // Étape PRODUIT conclue pour le woIdGuid courant au DÉBUT de la section.
            produitSectionWoGuid = (guidDebutProduit != null) ? guidDebutProduit : "";
            produitSectionAtteinte = true;
            LogBus.api(node, "[PRODUIT] validation conclue pour woIdGuid=" + produitSectionWoGuid
                    + " produitIdx=" + initValidatedProductIdx
                    + (produitDeepLinkIntrouvableRaison != null ? " (introuvable)" : ""));
            if (etatLivraisonActiveDetecte("runInitSequence (après PRODUIT)")) return;

            // ✅ AJOUTÉ (27 août 2026, demande Paul — "il devrait y en avoir
            // 7... j'avais le bon produit dès le départ, je ne sais pas
            // pourquoi") — nouvelle section, synchrone, visible. Ne
            // remplace pas la logique existante (le repli async dans
            // lancerScanProduits reste en place, pour le cas où le scan
            // matériel n'a pas encore de cache) — celle-ci donne une
            // PREMIÈRE tentative rapide, synchrone, journalisée
            // clairement comme une vraie étape numérotée, avant même que
            // le scan matériel ne parte.
            runSectionWithRetry(InitSection.COMPARAISON_TICKET, 3, true, () -> {
                if (serialFromArgs == null || serialFromArgs.trim().isEmpty()) return false;
                org.json.JSONObject backupPayload = lireActiveProductDepuisDeliverySummary(
                        lastKnownTicketNo, serialFromArgs.trim());
                if (backupPayload == null) {
                    LogBus.api(node, "[COMPARAISON_TICKET] aucune correspondance trouvée dans delivery_summary "
                            + "pour serial=" + serialFromArgs + " ticket=" + lastKnownTicketNo);
                    return false;
                }
                int idxTrouve = com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.optFirstInt(backupPayload, -1, "active_product", "product_number");
                double presetTrouve = com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.optFirstDouble(backupPayload, -1, "preset_requested", "preset_net_l");
                LogBus.api(node, "[COMPARAISON_TICKET] trouvé — produit=" + idxTrouve
                        + " preset=" + presetTrouve + "L (dernier ticket connu, BD vierge)");
                // ✅ AJOUTÉ (28 août 2026, demande Paul — "il trouve le
                // dernier ticket_number par le json c'est quoi ton affaire
                // tu as encore oublié") — ce même JSON (backupPayload),
                // déjà en main pour produit/preset, contient AUSSI
                // ticket_no/sale_no — jamais extraits ni appliqués à
                // l'écran jusqu'ici, alors que ce mécanisme (repli sur le
                // dernier résultat connu par #série, via
                // lireActiveProductDepuisDeliverySummary) existe déjà
                // précisément pour ce cas — BD vierge, avant tout vrai
                // onTicketInfo(). Applique maintenant ticket_no/sale_no
                // ici aussi, synchrone, dès cette même étape d'init —
                // pas besoin d'attendre le premier heartbeat ou Status(B).
                String ticketJson = backupPayload.optString("ticket_no", "");
                String saleNoJson = backupPayload.optString("sale_no", "");
                if (!ticketJson.isEmpty() && (lastKnownTicketNo == null || lastKnownTicketNo.isEmpty())) {
                    lastKnownTicketNo = ticketJson;
                    if (controller != null && !saleNoJson.isEmpty()) {
                        controller.dernierSaleNoConnu = saleNoJson;
                    }
                    final String ticketPourAffichageJson = ticketJson;
                    if (ui != null) {
                        ui.post(() -> {
                            if (!isAdded() || getView() == null) return;
                            afficherTicketEtSaleNumberAvecSoulignement(ticketPourAffichageJson);
                            if (txtDeliveryUid != null && serialFromArgs != null
                                    && currentWoNum != null && !currentWoNum.isEmpty()) {
                                txtDeliveryUid.setText("Delivery UID : "
                                        + currentWoNum.trim() + "-" + ticketPourAffichageJson.trim());
                            }
                        });
                    }
                }
                if (idxTrouve > 0 && idxTrouve <= 16) {
                    // ✅ CORRIGÉ (28 août 2026, demande Paul — "chaque init
                    // devait avoir rempli sa condition, si je n'ai pas le
                    // produit et que le produit n'est pas confirmé entre
                    // fieldservice et le registre on annule la livraison")
                    // — trouvé : cette ligne marquait initValidatedProductIdx
                    // depuis CE repli (BD/JSON), SANS jamais comparer contre
                    // produitDeepLinkPourAnnulation (ce que FieldService
                    // attend réellement) — court-circuitant silencieusement
                    // la vraie validation de l'étape PRODUIT juste avant.
                    // Si un produit précis est attendu du deep link,
                    // laisse PRODUIT être la SEULE autorité pour marquer
                    // "validé" — ce repli reste provisoire à l'écran
                    // (juste en dessous), mais ne satisfait plus jamais la
                    // condition d'annulation à sa place.
                    boolean produitAttenduPrecis = produitDeepLinkPourAnnulation != null
                            && !produitDeepLinkPourAnnulation.trim().isEmpty();
                    if (!produitAttenduPrecis) {
                        initValidatedProductIdx = idxTrouve - 1;
                    }
                    // ✅ CORRIGÉ (28 août 2026, demande Paul — "pourquoi
                    // n'es-tu pas capable de laisser tranquille la section
                    // produit et preset, après la livraison") — trouvé LE
                    // vrai trou de mon correctif d'hier : j'avais retiré
                    // l'assignation du flag ICI (pour ne plus bloquer le
                    // vrai scan), mais j'avais oublié de GARDER l'écriture
                    // écran elle-même derrière ce même flag. Résultat :
                    // runInitSequence() qui se relance légitimement pour
                    // une 2e/3e livraison dans la même session de tab (le
                    // produit ayant déjà été résolu par le VRAI scan durant
                    // la 1ère) repassait ici et réécrasait quand même
                    // l'écran avec ce repli grossier. N'applique plus RIEN
                    // à l'écran si déjà résolu pour cette session — la
                    // seule vraie raison de changer reste un deep link
                    // (étape PRODUIT) ou un changement manuel.
                    if (produitDejaResoluPourCetteSession) {
                        return true;
                    }
                    final int idxPourUi = idxTrouve;
                    final double presetPourUi = presetTrouve;
                    final String serialPourLabel = serialFromArgs;
                    if (ui != null) {
                        ui.post(() -> {
                            if (!isAdded() || getView() == null) return;
                            if (spnProduct != null && idxPourUi >= 1 && idxPourUi <= 16) {
                                String label = String.valueOf(idxPourUi);
                                try {
                                    com.pa.lcr.lcp.storage.RegisterProductStore storeLabel =
                                            new com.pa.lcr.lcp.storage.RegisterProductStore(requireContext());
                                    try {
                                        // ❌ CORRIGÉ (9 sept 2026, demande Paul — capture
                                        // d'écran confirmant "1" affiché au lieu de "1 -
                                        // PROPANE (prod1) [Aucun]", après COMPARAISON_TICKET
                                        // cette fois, pas initUi()) — trouvé, avec certitude :
                                        // noteIdx est 1-based PARTOUT ailleurs dans le code
                                        // (confirmé par le scan lui-même — "[SCAN] Produit 1:
                                        // ...", jamais "Produit 0" — et par initUi(), qui
                                        // utilise l'index directement sans jamais soustraire
                                        // 1, et qui fonctionne). Ce "-1" ici faisait chercher
                                        // le mauvais slot à chaque fois, la recherche échouait
                                        // TOUJOURS, et le code retombait sur le chiffre brut.
                                        com.pa.lcr.lcp.storage.RegisterProductStore.Row rowLabel =
                                                storeLabel.findByNoteIdx(serialPourLabel, idxPourUi);
                                        if (rowLabel != null) label = rowLabel.toSpinnerLabel();
                                    } finally {
                                        try { storeLabel.close(); } catch (Exception ignored) {}
                                    }
                                } catch (Exception ignored) {}
                                spnProduct.setText(label, false);
                            }
                            if (presetPourUi > 0 && edtPreset != null) {
                                edtPreset.setText(String.valueOf(presetPourUi));
                            }
                            LogBus.api(node, "[COMPARAISON_TICKET] appliqué à l'écran (provisoire, le vrai scan peut encore l'affiner) — produit index="
                                    + idxPourUi + " preset=" + presetPourUi + "L");
                        });
                    }
                }
                return idxTrouve > 0;
            });
            if (etatLivraisonActiveDetecte("runInitSequence (après COMPARAISON_TICKET)")) return;

            // 2) PRESET — VALIDÉ et affiché, pas écrit au registre ici.
            runSectionWithRetry(InitSection.PRESET, 4, true, () -> {
                String presetStr = (getArguments() != null) ? getArguments().getString("preset") : null;
                double presetL = 0.0;
                try { if (presetStr != null && !presetStr.isEmpty()) presetL = Double.parseDouble(presetStr); }
                catch (NumberFormatException ignored) {}
                initValidatedPresetL = presetL;
                final double presetLFinal = presetL;
                if (ui != null && edtPreset != null) {
                    ui.post(() -> edtPreset.setText(presetLFinal > 0
                            ? String.valueOf(presetLFinal) : edtPreset.getText().toString()));
                }
                return controller != null;
            });
            if (etatLivraisonActiveDetecte("runInitSequence (après PRESET)")) return;

            // 3) LIVE — net/gross, tickets liés, CONNECTED READY
            runSectionWithRetry(InitSection.LIVE, 5, false, () -> {
                if (controller == null) return false;
                controller.requestLiveSample();
                return true;
            });
            if (etatLivraisonActiveDetecte("runInitSequence (après LIVE)")) return;

            // 4) RETOUR_WO — WO lié au ticket_number/sale_number
            runSectionWithRetry(InitSection.RETOUR_WO, 6, false, () -> {
                rechercherWoDepuisRegistre();
                // ✅ AJOUTÉ (28 août 2026, demande Paul — "le bouton bleu
                // doit être présent dès la fin des inits car le tab
                // devrait tout avoir en main déjà... si j'ai eu un crash
                // et que je réinstall je veux récupérer et retourner dans
                // le bon de travail de fieldservice") — rechercherWoDepuisRegistre()
                // trouve le WO pour une NOUVELLE livraison (via le registre),
                // mais ne déclenche jamais la logique du bouton bleu
                // lui-même (updateButtons(), qui interroge LcrDeliveryStatusDb
                // — une BD SQLite PERSISTÉE, donc valide même après un
                // crash+réinstall, puisqu'elle ne dépend d'aucune variable
                // de session en mémoire).
                // ✅ CORRIGÉ (28 août 2026, demande Paul — "chaque point
                // doit donner sa confirmation avant de passer au suivant...
                // normalement quand on a connected ready c'est que tout le
                // tab est prêt à recevoir une commande") — avant, cette
                // étape se marquait "OK" dès que updateButtons() était
                // APPELÉ, jamais quand sa vraie décision (lecture BD en
                // arrière-plan) était TERMINÉE — ACTION (7/7) pouvait donc
                // se déclarer prête avant que btnRetourWO ait sa bonne
                // visibilité. CountDownLatch : attend la vraie fin de
                // updateButtons() (via son doneSignal), borné à 3s — au-delà,
                // continue quand même (comme les autres étapes en retry),
                // mais dans l'immense majorité des cas la lecture BD prend
                // une fraction de seconde, largement sous ce délai.
                if (controller != null && ui != null) {
                    final DeliveryState stPourBouton = controller.getState();
                    final java.util.concurrent.CountDownLatch doneSignal =
                            new java.util.concurrent.CountDownLatch(1);
                    ui.post(() -> {
                        if (!isAdded() || getView() == null) { doneSignal.countDown(); return; }
                        updateButtons(stPourBouton, doneSignal);
                    });
                    try {
                        boolean confirme = doneSignal.await(3, java.util.concurrent.TimeUnit.SECONDS);
                        if (!confirme) {
                            LogBus.api(node, "[INIT] RETOUR_WO — updateButtons() pas confirmé après 3s, on continue quand même");
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                return true;
            });
            if (etatLivraisonActiveDetecte("runInitSequence (après RETOUR_WO)")) return;

            // 5) ACTION — activée seulement après affichage de LIVE
            initSectionStatus.put(InitSection.ACTION, InitSectionStatus.OK);
            initSectionLog(InitSection.ACTION, 7, "activée");
          } finally {
            LogBus.api(node, "[INIT-TIMING] finally atteint — flag remis à false — +"
                + (System.currentTimeMillis() - initStartMs) + "ms depuis le démarrage");
            initSequenceRunning.set(false);
            // ✅ AJOUTÉ (14 oct 2026, demande Paul) — le deep link (woIdGuid)
            // est arrivé APRÈS le début de l'étape PRODUIT de ce cycle (prefill
            // a sauté la revalidation parce que le cycle était en vol) : le
            // produit n'a donc pas été validé pour CE deep link. Un seul
            // nouveau cycle par woIdGuid, jamais de boucle.
            try {
                String g = currentWoIdGuid;
                if (g != null && !g.isEmpty() && produitSectionAtteinte
                        && !g.equals(produitSectionWoGuid) && !g.equals(relanceInitPourGuid)) {
                    relanceInitPourGuid = g;
                    produitDejaResoluPourCetteSession = false;
                    produitVerificationTerminee = false;
                    LogBus.api(node, "[PRODUIT] relance du cycle d'init — le deep link (woIdGuid=" + g
                            + ") est arrivé après l'étape PRODUIT du cycle précédent");
                    runInitSequence();
                }
            } catch (Exception eRelance) {
                LogBus.api(node, "[PRODUIT] relance ERR (non-bloquant): " + eRelance.getMessage());
            }
          }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // ✅ AJOUTÉ (26 août 2026) — LA correction : si bg.execute()
            // rejette la soumission elle-même, remettre le flag ici
            // directement, puisque le finally interne ne se déclenchera
            // jamais dans ce cas précis.
            LogBus.api(node, "[INIT] runInitSequence: bg.execute() a rejeté la tâche (Fragment "
                + "probablement pas encore prêt) — flag remis à false immédiatement, pas de blocage permanent");
            initSequenceRunning.set(false);
        }
    }


    private String tabTransportKey = null;
    private volatile boolean tabMediaReady = true;
    private volatile boolean pendingReconnect = false;
    private volatile String tabMediaShort = "—";
    private String serialFromArgs = null;

    // ✅ AJOUTÉ (27 août 2026, demande Paul — "si on a l'adresse mac du BT
    // on le veut aussi") — même principe que serial_id/lcrnode/wo_id_guid
    // corrigés le 26 août : extrait le MAC directement de tabTransportKey
    // (format "BT:00:01:95:87:72:A1") plutôt que de dépendre d'un champ
    // séparé qui pourrait ne jamais être peuplé. Retourne null pour USB/TCP
    // (pas de MAC pertinent dans ce cas).
    private String extraireMacDuTransportKey() {
        if (tabTransportKey == null || !tabTransportKey.startsWith("BT:")) return null;
        String mac = tabTransportKey.substring(3).trim();
        return mac.isEmpty() ? null : mac;
    }
    private String transportFromArgs = null;
    private boolean starting = false;
    // ✅ Scan auto produits (4 août 2026, demande Paul) — évite un déclenchement
    // en boucle si l'état oscille CONNECTED/DISCONNECTED/CONNECTED rapidement.
    private volatile boolean autoProductScanInFlight = false;
    // ✅ FIX CRITIQUE (10 août 2026, demande Paul — "pourquoi Auto-scan
    // produits se déclenche deux fois") — trouvé : le drapeau ci-dessus est
    // propre à CHAQUE INSTANCE de fragment. Si deux instances existent
    // brièvement pour le même tab (le même genre de duplication qu'on a
    // chassée toute la journée — FragmentTransaction asynchrone), chacune a
    // son propre drapeau à false et lance indépendamment son propre scan.
    // Ce verrou statique, partagé entre TOUTES les instances et indexé par
    // "node:serial", garantit qu'un seul scan matériel se produit pour un
    // registre donné, peu importe combien d'instances de fragment existent
    // momentanément.
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> autoProductScanInFlightGlobal =
        new java.util.concurrent.ConcurrentHashMap<>();
    // ✅ CORRIGÉ (24 août 2026, demande Paul — même principe que
    // validationEnCours plus tôt aujourd'hui) — un simple Set qui reste
    // coincé pour toujours si un seul chemin de code oublie de le
    // retirer est un risque réel, déjà rencontré aujourd'hui ailleurs.
    // Remplacé par une Map horodatée — une entrée plus vieille que 30s est
    // traitée comme expirée, peu importe pourquoi elle n'a jamais été
    // retirée explicitement.
    private static final long AUTO_SCAN_LOCK_EXPIRATION_MS = 30_000;
    private static boolean autoScanLockAcquire(String key) {
        long now = System.currentTimeMillis();
        Long existant = autoProductScanInFlightGlobal.putIfAbsent(key, now);
        if (existant == null) return true; // acquis, personne d'autre ne le tenait
        if (now - existant > AUTO_SCAN_LOCK_EXPIRATION_MS) {
            // expiré — on force l'acquisition malgré tout
            autoProductScanInFlightGlobal.put(key, now);
            return true;
        }
        return false; // vraiment tenu par quelqu'un d'autre, récemment
    }
    private static void autoScanLockRelease(String key) {
        autoProductScanInFlightGlobal.remove(key);
    }
    // "Armé" à l'activation du tab, consommé au premier CONNECTED qui suit —
    // garantit un déclenchement unique par activation de tab, au vrai moment
    // où le registre devient CONNECTED READY (pas sur un délai fixe arbitraire).
    private volatile boolean autoScanArmedForThisActivation = false;

    // ✅ (4 août 2026) — accesseur pour DeepLinkHandler : permet d'attendre la
    // fin du scan auto produits avant de démarrer une livraison sur un tab
    // qui vient tout juste d'être créé (voir lancerLivraison()).
    public boolean isAutoProductScanBusy() {
        return autoScanArmedForThisActivation || autoProductScanInFlight;
    }
    private long startingSinceMs = 0L;
    private volatile boolean cancelInProgress = false;
    // ✅ AJOUTÉ (25 sept 2026, demande Paul — "si j'entre dans l'apk en
    // basculant par la fonction android, je ne dois en aucun cas
    // démarrer une nouvelle livraison car elle n'a pas été demandé...
    // il faut absolument que le tab puisse reconnaître que ce n'est pas
    // un deeplink qui l'appelle") — drapeau à usage unique, posé
    // UNIQUEMENT dans prefillFromDeepLink() (le vrai point d'entrée
    // exclusif du deep link, confirmé par le garde woIdGuid non vide
    // déjà en place là), consommé (remis à false) par
    // checkPendingDeliveryForThisRegister() — pas une question de
    // délai/fraîcheur, une vraie reconnaissance de la source de cet
    // onResume() précis. Un simple retour par le sélecteur de tâches
    // Android (aucun nouvel Intent, juste onResume()) ne pose jamais ce
    // drapeau — la relance automatique d'un job STARTED reste possible
    // seulement quand un vrai deep link vient tout juste d'arriver.
    private volatile boolean venantDunVraiDeepLink = false;

    // ✅ Contexte WO stable du fragment — peuplé une fois au deep link initial,
    // jamais effacé par les flux concurrents (ActiveDeliveryStore peut être
    // écrasé/vidé par annulation, autre poll, etc. — ces champs ne le sont pas)
    private volatile String currentWoNum    = "";
    // ✅ Suivre le dernier ticket_no traité pour permettre une re-détection quand
    // le registre passe à un nouveau ticket/WO — sans ça, currentWoNum restait figé
    // sur la première valeur trouvée (deep link, bouton C annulé, ActiveDeliveryStore)
    // pour toute la durée de vie du tab, bloquant la détection de tout ticket suivant.
    private volatile String lastTicketDetected = "";
    // ✅ FIX (7 août 2026, demande Paul) — évite de reconstruire delivery_uid
    // en boucle pour le même ticket déjà résolu (voir onTicketInfo).
    private volatile String lastUidReconstructedForTicket = "";
    // ✅ FIX CRITIQUE (7 août 2026, demande Paul — "je n'ai toujours pas le
    // delivery-uid dans le tab") — trouvé le vrai bug : mon propre cache
    // ci-dessus est un champ de l'INSTANCE du fragment, pas de la vue.
    // initUi() remet txtDeliveryUid à "—" à CHAQUE recréation de vue
    // (comportement Android normal, pas juste à la création initiale). Mais
    // le cache, lui, survit à cette recréation — donc la reconstruction
    // était sautée ("déjà fait pour ce ticket"), laissant la NOUVELLE vue
    // bloquée sur "—" pour toujours, même si le calcul avait réussi
    // auparavant. Ce champ garde maintenant la VALEUR calculée, pas juste
    // un drapeau — pour pouvoir la réappliquer directement si la vue se
    // recrée, sans dépendre d'un nouvel événement onTicketInfo.
    private volatile String lastUidReconstructedValue = null;
    // ✅ FIX (7 août 2026, demande Paul — "même le ticket_number ne
    // s'affichait pas") — même bug que delivery_uid, mais touche aussi
    // ticketNo : initUi() le remet à "—" à chaque recréation de vue, et
    // rien ne le réappliquait avant le prochain onTicketInfo() (qui peut
    // tarder si la session est dans un état transitoire/fantôme au moment
    // exact de la recréation). Dernière valeur connue mise en cache ici,
    // réappliquée immédiatement dans initUi().
    private volatile String lastKnownTicketNo = null;
    // ✅ AJOUTÉ (2 sept 2026) — expose lastKnownTicketNo pour le garde-fou
    // pré-armement (DeepLinkHandler) : "si j'ai le ticket_number c'est
    // bon" — permet de vérifier un ticket déjà connu sans exposer le
    // champ private directement.
    public String getLastKnownTicketNo() { return lastKnownTicketNo; }
    // ✅ FIX (4 août 2026, demande Paul — "j'ai commencé le logcat... tout est
    // présent dans ça", en creusant pourquoi l'export Support de 300 lignes
    // ne remontait pas jusqu'à l'échec réel) — un ticket qui échoue en
    // continu (ex. pas encore synchronisé Dataverse) relançait la cascade
    // complète (DB+Dataverse+backup) à CHAQUE poll (~100-800ms), sans aucun
    // throttle — des dizaines de lignes LogBus/seconde, assez pour noyer les
    // 300 lignes de l'export Support en quelques secondes et enterrer les
    // vrais événements de diagnostic sous le bruit. Le comportement voulu
    // (retenter jusqu'au succès, ne jamais verrouiller sur un échec) est
    // conservé — seule la CADENCE des tentatives est plafonnée.
    private volatile String lastFailedTicket = "";
    private volatile long lastFailedAttemptMs = 0L;
    private static final long WO_DETECT_RETRY_COOLDOWN_MS = 3000L;
    // ✅ AJOUTÉ (11 août 2026, demande Paul — "si on l'a, on veut aussi
    // voir qu'il a été traité comme il faut, inutile de l'avoir 200 fois")
    // — le mécanisme de retry lui-même reste inchangé (légitime de
    // réessayer un ticket qui échoue), mais le LOG "recherche dans DB" ne
    // s'affiche maintenant qu'à la PREMIÈRE tentative pour ce ticket —
    // les répétitions silencieuses en arrière-plan n'ajoutent rien de
    // nouveau à l'écran tant que rien ne change.
    private volatile String dernierTicketWoDetectLogue = null;
    // ✅ (fix 31 juillet 2026) Limite les appels MSAL — checkAndPullMissingDeliveryDetail()
    // est maintenant appelée à chaque activation d'onglet (pas seulement Status(B)), ce qui
    // pouvait spammer des demandes de token concurrentes et interférer avec d'autres flux
    // MSAL (ex: le push existant). On ne retente le pull Dataverse pour un même ticket
    // qu'après un délai de repos, pas à chaque activation d'onglet.
    private volatile String lastMissingDetailAttemptTicket = "";
    private volatile long lastMissingDetailAttemptTs = 0L;
    private static final long MISSING_DETAIL_COOLDOWN_MS = 60_000L;
    // ✅ true quand currentWoNum vient d'être fixé DIRECTEMENT (deep link / bouton C
    // avec contexte Field Service) — dans ce cas, la recherche par ticket_number
    // (lookupWoForTicket) ne doit PAS l'écraser, même si le registre affiche encore
    // le ticket de la livraison précédente au moment où onTicketInfo() se déclenche.
    private volatile boolean woNumFromDirectSource = false;
    private volatile boolean deliveryNotified = false; // guard anti-doublon notification
    private volatile String currentWoIdGuid = "";

    // ✅ AJOUTÉ (9 oct 2026, demande Paul) — stopid / productid : GUID Field Service du stop et
    // du produit, reçus par le deep link. Simplement TRANSPORTÉS (comme currentWoIdGuid),
    // jamais utilisés pour décider. guidsFsPourWo = le WO auquel ils appartiennent : les
    // accesseurs ne retournent JAMAIS une valeur d'un autre WO (voir poserGuidsFs).
    private volatile String currentStopId    = "";
    private volatile String currentProductId = "";
    private volatile String guidsFsPourWo    = "";

    private boolean guidsFsValides() {
        String wo = currentWoNum;
        return wo != null && !wo.isEmpty() && wo.equals(guidsFsPourWo);
    }
    public String getCurrentStopId()    { return guidsFsValides() ? currentStopId    : ""; }
    public String getCurrentProductId() { return guidsFsValides() ? currentProductId : ""; }

    // Même WO : une valeur non vide remplace, une valeur vide ne remplace jamais une valeur
    // valide (même règle que currentWoIdGuid). Autre WO : on repart de ce qui est fourni.
    private void poserGuidsFs(String wo, String stop, String prod) {
        if (wo == null || wo.isEmpty()) return;
        String s = stop != null ? stop : "";
        String p = prod != null ? prod : "";
        if (!wo.equals(guidsFsPourWo)) {
            currentStopId = s;
            currentProductId = p;
            guidsFsPourWo = wo;
        } else {
            if (!s.isEmpty()) currentStopId = s;
            if (!p.isEmpty()) currentProductId = p;
        }
    }

    // ✅ FIX (2026-07-29) : produit et preset du deep link mémorisés ici, et non
    // seulement poussés dans spnProduct/edtPreset. Le diagnostic de reconnexion
    // tourne en thread de fond et doit relayer ces valeurs à lancerLivraison()
    // sans lire de widget hors du thread UI.
    private volatile String currentProduit  = "";
    private volatile String currentPreset   = "";
    // ✅ AJOUTÉ (14 sept 2026, demande Paul — "on saisi dans support et
    // dataverse ce que le livreur a changé dans le produit et preset...
    // les tenir accountable mais aussi donner du lousse sur ce qu'il
    // livre") — exposé publiquement pour que DeepLinkHandler.lancerLivraison()
    // puisse comparer, au moment de l'armement, ce qui est réellement
    // envoyé (fProduct/fPresetD, potentiellement corrigé par le chauffeur
    // via startNewDeliveryC()) contre la demande d'origine du deep link
    // (ces deux champs, jamais modifiés après leur écriture initiale par
    // prefillFromDeepLink()).
    public String getCurrentProduitDeepLink() { return currentProduit; }
    public String getCurrentPresetDeepLink() { return currentPreset; }
    private static final int TAB_LOG_MAX_LINES = 400;
    private static final long LOG_REFRESH_MIN_MS = 800;
    private long lastLogRefreshMs = 0L;
    private boolean logRefreshPending = false;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    /** ✅ FIX (13 août 2026, demande Paul — inventaire complet suite au vrai
     *  crash trouvé dans DeepLinkHandler/btExec, même patron ici) — bg se
     *  ferme dans onDestroyView() (voir plus bas), et 23 usages répartis
     *  dans ce fragment pourraient recevoir un RejectedExecutionException
     *  si le Fragment est détruit pendant qu'une tâche est encore en vol
     *  (rotation d'écran, tab fermé, navigation). Enveloppe unique —
     *  capture spécifiquement cette exception, log plutôt que de planter
     *  toute l'app. */
    private void safeBg(Runnable task) {
        try {
            bg.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            android.util.Log.w("RegisterTabFragment", "safeBg: bg déjà fermé (Fragment probablement détruit "
                + "pendant une tâche en vol) — tâche abandonnée proprement au lieu de planter l'app");
        }
    }

    // ✅ (ajouté 3 août 2026, suite ratés démarrage livraison / RUNNING_FLOWING absent sur
    // BD vierge) — thread dédié SÉPARÉ de bg pour la cascade complète de recherche de ticket
    // (Dataverse + scan backup). Le fix précédent (fullTicketSearchArmed) limite la FRÉQUENCE
    // de cette cascade, mais pas sa DURÉE : sur une BD vierge, la première livraison échoue
    // garantie à l'étape 1 (rien n'existe encore) et déclenche donc systématiquement la
    // cascade complète — réseau + lecture de fichiers — qui bloquerait bg (partagé par 23
    // autres usages dans ce fragment, dont l'affichage RUNNING_FLOWING et btnRetourWO) pendant
    // toute sa durée si elle y restait. Isolée ici, elle ne peut plus jamais les retarder,
    // peu importe combien de temps elle prend.
    private final ExecutorService remoteSearchExecutor = Executors.newSingleThreadExecutor();

    private void scheduleLogRefresh() {
        if (txtLog == null) return;
        if (cbShowLog == null || !cbShowLog.isChecked()) return;
        // ✅ AJOUTÉ (12 août 2026, demande Paul — "quand j'ai le running_
        // flowing, garde le log du support en attente") — aucun
        // rafraîchissement visuel pendant l'écoulement actif, moment où le
        // tick a le plus besoin de priorité. Rien n'est perdu : les
        // événements continuent de s'accumuler normalement dans LogBus
        // (et sur disque via LogBusStore) — seul l'AFFICHAGE est différé.
        // Un rattrapage automatique se déclenche dès la sortie de
        // RUNNING_FLOWING (voir onStateChanged plus bas).
        try {
            if (controller != null && controller.getState() == DeliveryState.RUNNING_FLOWING) {
                logRefreshDeferredByFlowing = true;
                return;
            }
        } catch (Exception ignored) {}
        long now0 = System.currentTimeMillis();
        if (logUserScrolling && now0 < logUserScrollUntilMs) return;
        if (Looper.myLooper() != Looper.getMainLooper()) { ui.post(this::scheduleLogRefresh); return; }
        long now = System.currentTimeMillis();
        long dt = now - lastLogRefreshMs;
        if (dt >= LOG_REFRESH_MIN_MS && !logRefreshPending) {
            lastLogRefreshMs = now; refreshLogView(); return;
        }
        if (logRefreshPending) return;
        logRefreshPending = true;
        long delay = Math.max(0L, LOG_REFRESH_MIN_MS - dt);
        ui.postDelayed(() -> {
            logRefreshPending = false;
            lastLogRefreshMs = System.currentTimeMillis();
            refreshLogView();
        }, delay);
    }

    private void refreshDelCodeFromTickSnapshotThrottled() {
        try {
            DeliveryController c = controller;
            if (c == null) return;
            long now = System.currentTimeMillis();
            if (now - lastDelCodePollMs < DELCODE_POLL_MIN_MS) return;
            lastDelCodePollMs = now;
            // ✅ CORRIGÉ (26 août 2026, demande Paul — "pendant le live
            // tick on a un rafraîchissement, peux-tu me le trouver") —
            // trouvé : malgré son nom ("FromTickSnapshot"), cette méthode
            // rappelait api_tickSnapshot() elle-même — une vraie requête
            // réseau séparée et redondante toutes les 800ms pendant
            // RUNNING_FLOWING, en concurrence avec le tick principal.
            // getLastDelCode() lit directement la valeur déjà en cache
            // (lastTick, mise à jour à chaque vrai changement) — aucun
            // appel LCP.
            lastDelCode = c.getLastDelCode();
        } catch (Exception ignored) {}
    }

    private void installLogScrollInterceptionFix() {
        try {
            if (logScroll != null) {
                logScroll.setOnTouchListener((v, ev) -> {
                    try { if (regRootScroll != null) regRootScroll.requestDisallowInterceptTouchEvent(true); } catch (Exception ignored) {}
                    int a = ev.getActionMasked();
                    if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
                        logUserScrolling = true;
                        logUserScrollUntilMs = System.currentTimeMillis() + 1200L;
                    } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                        logUserScrolling = false;
                        logUserScrollUntilMs = System.currentTimeMillis() + 400L;
                    }
                    return false;
                });
            }
            if (txtLog != null) {
                txtLog.setOnTouchListener((v, ev) -> {
                    try { if (regRootScroll != null) regRootScroll.requestDisallowInterceptTouchEvent(true); } catch (Exception ignored) {}
                    int a = ev.getActionMasked();
                    if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
                        logUserScrolling = true;
                        logUserScrollUntilMs = System.currentTimeMillis() + 1200L;
                    } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                        logUserScrolling = false;
                        logUserScrollUntilMs = System.currentTimeMillis() + 400L;
                    }
                    return false;
                });
            }
        } catch (Exception ignored) {}
    }

    private void scrollLogToBottomOnly() {
        try {
            if (logScroll == null) return;
            final int rootY = (regRootScroll != null) ? regRootScroll.getScrollY() : -1;
            try {
                if (regRootScroll != null) regRootScroll.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
                if (regRootScroll != null) regRootScroll.requestDisallowInterceptTouchEvent(true);
            } catch (Exception ignored) {}
            logUserScrolling = true;
            logUserScrollUntilMs = System.currentTimeMillis() + 1200L;
            logScroll.post(() -> {
                try {
                    logScroll.requestFocus();
                    logScroll.fullScroll(View.FOCUS_DOWN);
                    if (regRootScroll != null && rootY >= 0) regRootScroll.scrollTo(0, rootY);
                } catch (Exception ignored) {
                } finally {
                    try { if (regRootScroll != null) regRootScroll.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS); } catch (Exception ignored) {}
                    logUserScrolling = false;
                    logUserScrollUntilMs = System.currentTimeMillis() + 400L;
                }
            });
        } catch (Exception ignored) {}
    }

    private final DeliveryControllerPort.Listener uiListener = new DeliveryControllerPort.Listener() {
        @Override
        public void onStateChanged(DeliveryState state) {
            ui.post(() -> {
                if (!isAdded() || getView() == null) return;
                if (starting && state == DeliveryState.RUNNING_FLOWING) starting = false;
                if (starting && (System.currentTimeMillis() - startingSinceMs) > 12000L)
                    starting = false;
                refreshDelCodeFromTickSnapshotThrottled();
                updateButtons(state);
                scheduleLogRefresh();

                // ✅ AJOUTÉ (4 sept 2026, demande Paul — "il faut avoir le
                // running_flowing du registre c'est lui le mettre") —
                // trouvé, confirmé par log réel : la ligne finale restait
                // coincée à RUNNING_FLOWING avec une valeur périmée
                // (RECUP-RUNNING), malgré un vrai mécanisme de fin déjà
                // existant côté poll — sans certitude sur pourquoi ce
                // mécanisme a raté. Vrai filet indépendant, ici : c'est le
                // VRAI ÉTAT PHYSIQUE DU REGISTRE (déjà affiché en direct
                // par ce même listener, source de vérité) qui déclenche la
                // finalisation — pas le poll séparé qui peut échouer.
                if (state == DeliveryState.CONNECTED && !finalisationFiletCetteTransition) {
                    finalisationFiletCetteTransition = true;
                    safeBg(() -> {
                        try {
                            DeliveryController cFiletFin = controller;
                            if (cFiletFin == null) return;
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbFiletFin =
                                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow safetyNetFin;
                            try {
                                safetyNetFin = dbFiletFin.getRunningFlowingSafetyNet(currentWoNum, serialFromArgs);
                            } finally {
                                try { dbFiletFin.close(); } catch (Exception ignored) {}
                            }
                            if (safetyNetFin == null || safetyNetFin.jobId == null || safetyNetFin.jobId.isEmpty()) return;
                            // ✅ CORRIGÉ (9 sept 2026, demande Paul —
                            // "j'étais en running_flowing, j'ai remplacé
                            // l'USB, je reviens et étrangement il est
                            // terminé, je n'ai jamais envoyé une fin de
                            // livraison") — trouvé, avec certitude : ce
                            // filet se déclenchait sur SEULEMENT
                            // state==CONNECTED, sans jamais vérifier que
                            // la livraison était VRAIMENT terminée (preset
                            // atteint). Un changement de transport
                            // (débranchement/rebranchement) fait passer
                            // l'état par CONNECTED aussi — ce filet
                            // finalisait alors la livraison EN PLEIN
                            // MILIEU, avec des valeurs figées à ce moment
                            // précis, jamais les vraies valeurs finales.
                            // Vérifie maintenant les mêmes bits officiels
                            // que partout ailleurs dans l'app
                            // (DC_NET_PRESET_REACHED/DC_GROSS_PRESET_REACHED)
                            // avant de finaliser quoi que ce soit — si le
                            // preset n'est pas vraiment atteint, reprend
                            // le suivi au lieu de déclarer la livraison
                            // terminée.
                            if (!cFiletFin.registreADemarreApresRun(safetyNetFin.jobId)) {
                                LogBus.api(node, "[FILET-CONNECTED] CMD_RUN envoyé mais le registre n'a jamais démarré (aucun « livraison active ») — "
                                    + "pas de finalisation, traité par le suivi du deep link — jobId=" + safetyNetFin.jobId);
                                return;
                            }
                            int dcVerifFilet = cFiletFin.getLastDelCode();
                            boolean presetVraimentAtteint =
                                (dcVerifFilet & com.pa.lcr.lcp.LcpLink.DC_NET_PRESET_REACHED) != 0
                                || (dcVerifFilet & com.pa.lcr.lcp.LcpLink.DC_GROSS_PRESET_REACHED) != 0;
                            if (!presetVraimentAtteint) {
                                LogBus.api(node, "[FILET-CONNECTED] état CONNECTED atteint mais preset PAS vraiment atteint (delCode=0x"
                                    + Integer.toHexString(dcVerifFilet) + ") — probablement un changement de transport, pas une vraie fin. "
                                    + "Reprise du suivi au lieu de finaliser — jobId=" + safetyNetFin.jobId);
                                MainActivity mainReprise2 = (MainActivity) getActivity();
                                if (mainReprise2 != null && mainReprise2.getDeepLinkHandler() != null) {
                                    mainReprise2.getDeepLinkHandler().reprendreLivraisonEnAttente(
                                        safetyNetFin.jobId, node, safetyNetFin.woNum, safetyNetFin.woIdGuid,
                                        serialFromArgs, tabTransportKey != null ? tabTransportKey.trim() : "");
                                }
                                return;
                            }
                            LogBus.api(node, "[FILET-CONNECTED] registre revenu à CONNECTED, ligne RUNNING_FLOWING non résolue trouvée — jobId="
                                + safetyNetFin.jobId + " — vraie lecture fraîche forcée");
                            // ✅ AJOUTÉ (9 sept 2026, demande Paul — "il ne
                            // faut pas oublier de faire une derniere
                            // lecture du net et gross avant d'écrire...
                            // actuellement j'ai 10.4 le registre affiche
                            // 10.5") — trouvé, avec certitude : ce chemin
                            // de finalisation forcée faisait une seule
                            // lecture immédiate, sans jamais le même
                            // délai de stabilisation + relecture de
                            // confirmation déjà en place ailleurs depuis
                            // le 14 août ("ce qui est affiché est ce qui
                            // est facturé" — un reliquat de débit peut
                            // continuer de s'accumuler un court instant
                            // après l'arrêt, fermeture progressive du
                            // solénoïde). Même filet ici, jamais
                            // implémenté pour ce chemin précis.
                            double[] ngFraisAvant = cFiletFin.readNetGrossFromHardware();
                            try { Thread.sleep(400); } catch (InterruptedException ignoredSleep) { Thread.currentThread().interrupt(); }
                            double[] ngFrais = cFiletFin.readNetGrossFromHardware();
                            if (ngFrais[0] < 0 && ngFraisAvant[0] >= 0) ngFrais = ngFraisAvant; // relecture échouée — garde la première capture
                            if (ngFraisAvant[0] >= 0 && ngFrais[0] >= 0 && (ngFraisAvant[0] != ngFrais[0] || ngFraisAvant[1] != ngFrais[1])) {
                                LogBus.api(node, "[FILET-CONNECTED] reliquat de débit détecté après arrêt — net "
                                    + ngFraisAvant[0] + "→" + ngFrais[0] + ", gross " + ngFraisAvant[1] + "→" + ngFrais[1]
                                    + " (valeur confirmée retenue)");
                            }
                            double netFin = (ngFrais[0] >= 0) ? ngFrais[0] : parseDisplayNet();
                            double grossFin = (ngFrais[1] >= 0) ? ngFrais[1] : parseDisplayGross();
                            String ticketFin = cFiletFin.api_readTicketNo23Frais();
                            if (ticketFin == null || ticketFin.isEmpty()) ticketFin = lastKnownTicketNo;
                            org.json.JSONObject extraFilet = new org.json.JSONObject();
                            org.json.JSONObject resultFilet = new org.json.JSONObject();
                            resultFilet.put("ticket_no", ticketFin != null ? ticketFin : "");
                            resultFilet.put("sale_no", ticketFin != null ? ticketFin : "");
                            resultFilet.put("fs_net_l", netFin);
                            resultFilet.put("fs_gross_l", grossFin);
                            resultFilet.put("product_number", safetyNetFin.produitNo);
                            resultFilet.put("preset_requested", safetyNetFin.presetL);
                            extraFilet.put("result", resultFilet);
                            extraFilet.put("jobId", safetyNetFin.jobId);
                            extraFilet.put("preset_requested", safetyNetFin.presetL);
                            // ✅ AJOUTÉ (23 sept 2026, demande Paul — confirmé
                            // par log réel, ticket 274/apr-5004527: la
                            // détection normale (pollJobUntilDone) et
                            // FILET-CONNECTED ont fini par finaliser TOUS
                            // LES DEUX pour le même job — la détection
                            // normale en premier (avec le vrai résultat
                            // enrichi), puis FILET-CONNECTED juste après,
                            // écrasant avec son propre format minimal. Le
                            // délai de stabilisation de 400ms ci-dessus
                            // (9 sept) crée exactement cette fenêtre de
                            // course. Revérifie l'état actuel juste avant
                            // d'écrire — si déjà SYNCED entretemps, la
                            // détection normale a gagné, on ne fait rien.
                            boolean dejaFinaliseAilleurs = false;
                            try {
                                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbVerifFinal =
                                    new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                                try {
                                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow rowVerifFinal =
                                        dbVerifFinal.getByJobId(safetyNetFin.jobId);
                                    if (rowVerifFinal != null
                                            && com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING.equals(rowVerifFinal.syncStatus) == false) {
                                        dejaFinaliseAilleurs = true;
                                    }
                                } finally {
                                    try { dbVerifFinal.close(); } catch (Exception ignored) {}
                                }
                            } catch (Exception ignoredVerifFinal) {}
                            if (dejaFinaliseAilleurs) {
                                LogBus.api(node, "[FILET-CONNECTED] déjà finalisée par la détection normale entretemps — jobId="
                                    + safetyNetFin.jobId + " — rien à faire");
                                return;
                            }
                            MainActivity mainFilet = (MainActivity) getActivity();
                            if (mainFilet != null) {
                                mainFilet.onDeliveryEnded(currentWoNum, currentWoIdGuid, extraFilet.toString(),
                                    node, serialFromArgs, (tabTransportKey != null ? tabTransportKey.trim() : ""));
                                LogBus.api(node, "[FILET-CONNECTED] finalisation forcée — jobId=" + safetyNetFin.jobId
                                    + " net=" + netFin + " gross=" + grossFin);
                            }
                        } catch (Exception eFiletFin) {
                            android.util.Log.w("RegisterTabFragment", "[FILET-CONNECTED] ERR: " + eFiletFin.getMessage());
                        }
                    });
                } else if (state != DeliveryState.CONNECTED) {
                    finalisationFiletCetteTransition = false;
                }
                // ✅ AJOUTÉ (12 août 2026) — rattrapage : si des événements se
                // sont accumulés pendant RUNNING_FLOWING sans être affichés
                // (log mis en attente exprès, voir scheduleLogRefresh), et
                // qu'on vient de SORTIR de cet état, forcer un vrai
                // rafraîchissement maintenant — rien n'est perdu, juste
                // rattrapé au bon moment.
                if (state != DeliveryState.RUNNING_FLOWING && logRefreshDeferredByFlowing) {
                    logRefreshDeferredByFlowing = false;
                    refreshLogView();
                }

                // ✅ FIX (LE chaînon manquant) : DeliveryState.DISCONNECTED n'était
                // JAMAIS traité spécifiquement ici — même après l'escalade
                // automatique (timeouts LCP répétés → shutdown(true) →
                // DISCONNECTED), rien ne réagissait pour lancer le diagnostic.
                // Le chauffeur devait deviner qu'il fallait cliquer un bouton,
                // alors que ça devrait se déclencher tout seul. Maintenant :
                // dès que le controller déclare DISCONNECTED, le diagnostic se
                // lance automatiquement, sans attendre un clic.
                if (state == DeliveryState.DISCONNECTED) {
                    tabMediaReady = false;
                    // ✅ AJOUTÉ (28 août 2026, demande Paul — "fermer
                    // toutes les connexions... empêcher la détection
                    // automatique afin que le test de validation soit
                    // complété") — trouvé : ce déclenchement automatique
                    // ne vérifiait jamais isValidationEnCours(). La
                    // fermeture volontaire des connexions au démarrage
                    // d'une validation (MainActivity.closeAllForValidation())
                    // met justement chaque contrôleur à DISCONNECTED —
                    // sans cette garde, ça relançait immédiatement le
                    // diagnostic automatique sur chaque tab, annulant
                    // l'effet recherché.
                    MainActivity mainAct = (MainActivity) getActivity();
                    if (mainAct != null && mainAct.isValidationEnCours()) {
                        android.util.Log.i("RegisterTabFragment", "onStateChanged: DISCONNECTED reçu, mais validation manuelle en cours — diagnostic automatique suspendu");
                        return;
                    }
                    android.util.Log.w("RegisterTabFragment", "onStateChanged: DISCONNECTED reçu — déclenchement automatique du diagnostic");
                    surErreurConnexion(
                        new java.io.IOException("Controller a déclaré DISCONNECTED (timeouts LCP répétés)"),
                        "AUTO_DISCONNECTED");
                }

                // ✅ CONNECTED post-livraison — forcer un refresh après 2s
                // pour laisser le temps à bg.execute (DB read pour btnRetourWO) de retourner
                if (state == DeliveryState.CONNECTED) {
                    ui.postDelayed(() -> {
                        if (!isAdded() || getView() == null || controller == null) return;
                        updateButtons(controller.getState());
                    }, 2000);
                }
                // Lire le vrai état ticket pending depuis le registre
                if (state == DeliveryState.CONNECTED) {
                    ui.postDelayed(() -> refreshDelCodeFromTickSnapshotThrottled(), 500);
                }


                // ✅ Si pas de WO préfillé — chercher via ticket_no du registre
                // ✅ FIX (11 août 2026, demande Paul — "si j'ai tout
                // l'information [dans la validation] c'est que tu as merdé
                // qq part dans l'apk") — trouvé : cette méthode fait une
                // VRAIE communication LCP (api_registerValidate) à 800ms
                // après CONNECTED — bien avant que le sondage automatique
                // n'ait fini de se stabiliser, et bien avant mon délai de
                // 3000ms sur Auto-scan. Un déclencheur de collision de plus
                // que je n'avais pas fermé. Décalé à 3500ms (après
                // Auto-scan) pour étaler les déclencheurs plutôt que de les
                // faire tous converger vers le même instant.
                if (state == DeliveryState.CONNECTED
                        && (currentWoNum == null || currentWoNum.isEmpty())) {
                    ui.postDelayed(() -> rechercherWoDepuisRegistre(), 3500);
                }

                // ✅ Scan auto produits (4 août 2026, demande Paul : "après
                // connected ready") — se déclenche uniquement si armé par
                // onTabActivated() (une activation de tab = un déclenchement
                // max). "Consommé" immédiatement pour qu'une reconnexion
                // CONNECTED ultérieure dans la même activation ne relance rien.
                // ✅ FIX (11 août 2026, demande Paul — même principe qu'avant,
                // délai ajusté) — 300ms était insuffisant en pratique : le
                // sondage live démarre dès CONNECTED mais n'a pas fini de se
                // stabiliser à 300ms, causant une collision confirmée par
                // logcat (rc=0x26 en cascade, risque réel d'escalade vers une
                // déconnexion forcée via le compteur liveSoftSkip séparé).
                // 3000ms laisse largement le temps aux premiers cycles de
                // sondage live de se stabiliser avant que le scan ne
                // commence à se disputer le registre.
                // ✅ CORRIGÉ (24 août 2026) — même bug, élargi pour accepter IDLE.
                if ((state == DeliveryState.CONNECTED || state == DeliveryState.IDLE) && autoScanArmedForThisActivation) {
                    autoScanArmedForThisActivation = false;
                    ui.postDelayed(RegisterTabFragment.this::autoScanProduitsSiNecessaire, 3000);
                }

                // ✅ Retour Field Service quand livraison terminée
                if (state == DeliveryState.ENDED) {
                    if (cancelInProgress) {
                        // Annulation — ne pas retourner dans FSM
                        // Remettre l'UI à zéro pour permettre une nouvelle livraison
                        cancelInProgress = false;
                        if (txtLive    != null) txtLive.setText("LIVE: CONNECTED — prêt pour nouvelle livraison");
                        if (txtQtyNet  != null) txtQtyNet.setText("NET: 0.0");
                        if (txtQtyGross != null) txtQtyGross.setText("GROSS: 0.0");
                        if (txtTicketNo != null) txtTicketNo.setText("Ticket Number : —");
                        if (txtDeliveryUid != null) txtDeliveryUid.setText("Delivery UID : —");
                    } else {
                        notifyDeliveryEndedToMainActivity();
                        rafraichirCumulWo();
                        // ✅ Forcer updateButtons même si notifyDeliveryEndedToMainActivity
                        // a été bloqué par deliveryNotified — le bouton retour doit toujours apparaître
                        ui.postDelayed(() -> {
                            if (!isAdded() || getView() == null || controller == null) return;
                            updateButtons(controller.getState());
                        }, 500);
                    }
                }

            });
        }

        @Override public void onProductsUpdated(List<ProductUiItem> products, int activeIndex0) {}

        @Override public void onLog(String message) { scheduleLogRefresh(); }

        @Override
        public void onError(String context, Throwable error) {
            LogBus.api(node, "[ERR][" + context + "] " + (error != null ? error.getMessage() : ""));
            scheduleLogRefresh();
        }

        @Override
        public void onLiveQty(double net, double gross) {
            dernierSignalVivantMs = android.os.SystemClock.elapsedRealtime();
            // ✅ CORRIGÉ (27 août 2026, demande Paul — "je veux le voir dans
            // le logcat pas ailleurs") — android.util.Log seulement
            // (logcat), pas LogBus (Support). Capturé au moment du vrai
            // callback, avant ui.post(), pour comparer avec le moment du
            // rendu réel à l'écran plus bas.
            final long seqRecu = qtyDisplaySeq.incrementAndGet();
            android.util.Log.i("QTY-CALLBACK", "#" + seqRecu + " reçu par le fragment — net=" + net + " gross=" + gross);
            ui.post(() -> {
                if (!isAdded() || getView() == null) return;
                // ✅ RETIRÉ (28 août 2026, demande Paul — "je garderais que
                // qty_callback") — QTY-AFFICHE (mesure du délai callback→
                // rendu réel) retiré, ainsi que tsRecu/delaiMs qui ne
                // servaient qu'à ce log. QTY-CALLBACK seul reste suffisant
                // pour confirmer que les valeurs arrivent au fragment.
                int d = lastDigits;
                try { if (controller != null) d = controller.getDisplayDigits(); } catch (Exception ignored) {}
                if (d < 0) d = 3;
                if (d > 6) d = 6;
                lastDigits = d;
                int show = Math.min(6, Math.max(0, d));
                String fmt = "%." + show + "f";
                if (txtQtyNet != null) txtQtyNet.setText("NET: " + String.format(Locale.ROOT, fmt, net));
                if (txtQtyGross != null) txtQtyGross.setText("GROSS: " + String.format(Locale.ROOT, fmt, gross));
                // ✅ AJOUTÉ (27 août 2026, demande Paul — "afin de retrouver
                // facilement... ce n'est pas un trouble de registre") —
                // visible directement, sans avoir besoin d'un log complet
                // pour vérifier si l'échelle utilisée correspond à ce que
                // le registre affiche physiquement.
                if (txtDecimalsInfo != null) {
                    txtDecimalsInfo.setText("Décimales : " + show + " (échelle=" + (int) Math.pow(10, show) + ")");
                }
            });
        }

        @Override
        public void onLiveStatus(String liveText) {
            dernierSignalVivantMs = android.os.SystemClock.elapsedRealtime();
            ui.post(() -> {
                if (!isAdded() || getView() == null) return;
                // ✅ AJOUTÉ (14 août 2026, demande Paul — "valider les
                // connexions au média... sonder les autres transports") —
                // sur une vraie déconnexion (shutdown réel du controller,
                // pas juste un changement d'état normal), déclenche le
                // chien de garde côté MainActivity.
                if (liveText != null && liveText.contains("DISCONNECTED")) {
                    try {
                        MainActivity main = (MainActivity) getActivity();
                        if (main != null && serialFromArgs != null && controller != null) {
                            main.probeKnownTransportsForLostRegister(
                                    serialFromArgs, getNodeFromArgs(), tabTransportKey);
                        }
                    } catch (Exception ignored) {}
                }
                // ✅ AJOUTÉ (14 août 2026, demande Paul — "il faut voir qu'il
                // y a un démarrage de livraison quand on arrive à
                // running_flowing"). Bref réaffichage, seulement sur la
                // transition (pas à chaque tick — lastLiveText le garantit).
                boolean venaitDeDemarrer = liveText != null && liveText.contains("RUNNING_FLOWING")
                        && (lastLiveText == null || !lastLiveText.contains("RUNNING_FLOWING"));
                if (venaitDeDemarrer) {
                    showInitGuide("Livraison démarrée...");
                    fadeOutInitGuide();
                }
                // ✅ AJOUTÉ (18 sept 2026, demande Paul — "aucune lecture
                // pendant running_flowing... trouve le bon moment pour
                // l'appliquer" — confirmé par un test réel où le registre
                // a basculé SaleNumber une DEUXIÈME fois en plein milieu
                // du flux, jamais attrapé sans un clic Status manuel,
                // puisque aucune lecture ne se fait pendant le flux, par
                // design voulu) — symétrique de venaitDeDemarrer
                // ci-dessus : détecte la SORTIE de RUNNING_FLOWING/
                // RUNNING_PAUSED (pas "pendant" le flux — après la
                // transition, une seule fois). C'est le seul moment
                // légitime pour une vraie lecture #22/#23 sans jamais
                // contrevenir à la règle du 28 août — le flux est déjà
                // terminé à cet instant précis, plus de tick 100ms à
                // protéger.
                boolean venaitDeTerminer = liveText != null && !liveText.contains("RUNNING_FLOWING")
                        && !liveText.contains("RUNNING_PAUSED")
                        && lastLiveText != null
                        && (lastLiveText.contains("RUNNING_FLOWING") || lastLiveText.contains("RUNNING_PAUSED"));
                if (venaitDeTerminer && controller != null) {
                    try {
                        String jobIdTermine = controller.getLastActiveJobId();
                        if (jobIdTermine != null && !jobIdTermine.isEmpty()) {
                            controller.forceRefreshTicketEtSaleNoPourJob(jobIdTermine);
                        }
                    } catch (Exception ignoredTermine) {}
                }
                // ✅ CORRIGÉ (28 août 2026, demande Paul — "on ne doit pas
                // toucher la partie actions tant que le flow n'est pas
                // confirmé pause, ceci cause de flash UI pour rien") —
                // updateButtons() (qui relance la vérif complète de
                // btnRetourWO + réévalue tous les boutons d'action)
                // s'exécutait à CHAQUE appel de onLiveStatus(), y compris
                // le heartbeat de 2s qui répète le même texte tant que
                // rien n'a changé. Ne réévalue les boutons que si le texte
                // Live a RÉELLEMENT changé — un vrai changement d'état
                // (ex: FLOW ON → FLOW OFF confirmé), jamais une simple
                // répétition périodique du même statut.
                boolean texteReelementChange = !java.util.Objects.equals(liveText, lastLiveText);
                lastLiveText = liveText;
                // Fin de livraison vue dans le texte LIVE : plus de « perte en livraison » possible.
                if (liveText != null && (liveText.contains("ENDING") || liveText.contains("TICKET") || liveText.contains("ENDED"))) livraisonVue = false;
                if (txtLive != null) txtLive.setText(liaisonPerdueCas != 0 ? texteLiaisonPerdue(liaisonPerdueCas) : liveText);
                ensureSerialVisibleThrottled();
                refreshDelCodeFromTickSnapshotThrottled();
                // ✅ AJOUTÉ (28 août 2026, demande Paul — "pourquoi je
                // n'ai plus de sales_number dans la partie régistre") —
                // trouvé : afficherTicketEtSaleNumberAvecSoulignement()
                // (seule fonction qui écrit txtSaleNo) n'était appelée que
                // depuis onTicketInfo(), lui-même déclenché seulement par
                // un Status(B) manuel ou le keep-alive (5-60s) — bien
                // moins souvent que la vraie donnée (dernierSaleNoConnu)
                // ne se rafraîchit en coulisse via d'autres lecteurs.
                // Piggyback sur ce même heartbeat (2s), mais ne touche
                // l'écran QUE si la valeur a vraiment changé depuis le
                // dernier affichage — même principe que texteReelementChange
                // juste au-dessus, pour ne pas réintroduire de flash inutile.
                if (controller != null) {
                    String saleNoActuel = controller.getDernierSaleNoConnu();
                    if (!java.util.Objects.equals(saleNoActuel, lastDisplayedSaleNo)) {
                        lastDisplayedSaleNo = saleNoActuel;
                        // ✅ CORRIGÉ (28 août 2026, demande Paul — "je n'ai
                        // pas de repli pour le ticket_number") — trouvé :
                        // asymétrie dans mon propre correctif précédent.
                        // lastKnownTicketNo n'est mis à jour QUE par
                        // onTicketInfo() (Status B/keep-alive), jamais par
                        // ce heartbeat — pouvait rester périmé/vide pendant
                        // que le Sale Number, lui, se rafraîchissait
                        // correctement. En mode repli (le cas le plus
                        // fréquent — Field #23 encore à 0, pas encore
                        // imprimé), ticket_no ET sale_no sont EXACTEMENT
                        // la même valeur (confirmé dans
                        // readTicketNo23Uncached()) — utilise donc
                        // saleNoActuel (frais) pour les deux dans ce cas,
                        // au lieu du champ potentiellement périmé.
                        String ticketPourAffichage =
                                controller.isDernierTicketSaleNumberFallback()
                                    ? saleNoActuel
                                    : lastKnownTicketNo;
                        afficherTicketEtSaleNumberAvecSoulignement(ticketPourAffichage);
                        // ✅ AJOUTÉ (28 août 2026, même correctif) —
                        // txtDeliveryUid n'était lui non plus jamais
                        // touché par ce heartbeat, seulement par
                        // onTicketInfo() — pouvait rester à "—" pendant
                        // que ticket_no/sale_no se rafraîchissaient
                        // correctement. Construit ici avec le même
                        // ticketPourAffichage désormais fiable.
                        if (txtDeliveryUid != null && currentWoNum != null
                                && !currentWoNum.isEmpty() && ticketPourAffichage != null
                                && !ticketPourAffichage.isEmpty()) {
                            txtDeliveryUid.setText("Delivery UID : "
                                    + currentWoNum.trim() + "-" + ticketPourAffichage.trim());
                        }
                        // ✅ AJOUTÉ (18 sept 2026, demande Paul — "si tu
                        // l'as dans le ui tu devrais aussi l'avoir dans
                        // le json... si le ui est devenu ex 254, le
                        // fichier le devient aussi") — même endroit
                        // exact que la mise à jour de l'UI juste
                        // au-dessus, protégé par la même condition
                        // (saleNoActuel a VRAIMENT changé) — pas une
                        // écriture à chaque battement de 2s, seulement
                        // au moment précis où l'UI elle-même change.
                        // ticketPourAffichage EST la dernière lecture
                        // réelle du champ #23 ou #22 (confirmé par
                        // isDernierTicketSaleNumberFallback() juste
                        // au-dessus) — jamais une valeur inventée.
                        // ✅ CORRIGÉ (18 sept 2026, même demande — "revoit
                        // l'entièreté du processus") — trouvé un vrai
                        // risque : lastActiveJobId (utilisé plus bas) ne
                        // se remet jamais à zéro entre deux livraisons,
                        // et ce battement tourne dans TOUS les états —
                        // sans garde, un changement de dernierSaleNoConnu
                        // après la fin d'une livraison (armement déjà
                        // supprimé par deleteArmementBackupAsync) aurait
                        // pu RECRÉER ce fichier supprimé avec un job_id
                        // périmé. Le but réel (confirmé par Paul) : ces
                        // données doivent permettre de reprendre une
                        // livraison après un crash sans AUCUNE lecture du
                        // registre (produit, preset, ticket_number,
                        // wo/delivery_uid déjà connus) — donc seulement
                        // pertinent PENDANT une vraie livraison active,
                        // jamais pendant CONNECTED/IDLE.
                        com.pa.lcr.lcp.DeliveryState etatActuelHeartbeat =
                            controller.getState();
                        boolean livraisonActiveHeartbeat =
                            etatActuelHeartbeat == com.pa.lcr.lcp.DeliveryState.PRESTART
                            || etatActuelHeartbeat == com.pa.lcr.lcp.DeliveryState.STARTING
                            || etatActuelHeartbeat == com.pa.lcr.lcp.DeliveryState.RUNNING_FLOWING
                            || etatActuelHeartbeat == com.pa.lcr.lcp.DeliveryState.RUNNING_PAUSED
                            // ✅ AJOUTÉ (18 sept 2026, même demande) —
                            // venaitDeTerminer (calculé plus haut) couvre
                            // exactement l'instant où le flux vient de finir
                            // — l'état est déjà CONNECTED à ce point précis,
                            // mais c'est justement LA correction qu'on
                            // cherche à attraper, pas une écriture périmée.
                            || venaitDeTerminer;
                        if (livraisonActiveHeartbeat) {
                        try {
                            String jobIdActuel = controller.getLastActiveJobId();
                            if (jobIdActuel != null && !jobIdActuel.isEmpty()
                                    && ticketPourAffichage != null && !ticketPourAffichage.isEmpty()) {
                                final String fJobIdActuel = jobIdActuel;
                                final String fTicketActuel = ticketPourAffichage.trim();
                                final String fWoNumActuel = currentWoNum;
                                final String fWoIdGuidActuel = currentWoIdGuid;
                                final String fStopIdActuel = getCurrentStopId();
                                final String fProductIdActuel = getCurrentProductId();
                                final String fSerialActuel = serialFromArgs;
                                final String fMacActuel = (tabTransportKey != null) ? tabTransportKey.trim() : "";
                                final int fNodeActuel = node;
                                safeBg(() -> {
                                    try {
                                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbHeartbeat =
                                            new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                                        try {
                                            android.content.ContentValues cvHeartbeat = new android.content.ContentValues();
                                            cvHeartbeat.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_JOB_ID, fJobIdActuel);
                                            cvHeartbeat.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_WO_NUM, fWoNumActuel);
                                            cvHeartbeat.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TICKET_NO, fTicketActuel);
                                            cvHeartbeat.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SALE_NO, fTicketActuel);
                                            dbHeartbeat.upsertByJobId(cvHeartbeat);
                                        } finally {
                                            try { dbHeartbeat.close(); } catch (Exception ignored) {}
                                        }
                                        com.pa.lcr.lcp.storage.LocalDeliveryBackup.BackupMatch existantHeartbeat =
                                            com.pa.lcr.lcp.storage.LocalDeliveryBackup.findLatestByTicketNo(
                                                requireContext(), fJobIdActuel);
                                        org.json.JSONObject payloadHeartbeat;
                                        if (existantHeartbeat != null && existantHeartbeat.json != null) {
                                            payloadHeartbeat = existantHeartbeat.json;
                                        } else {
                                            // ✅ CORRIGÉ (23 sept 2026, demande
                                            // Paul — "je veux le payload
                                            // complet produit, type produit,
                                            // code produit, preset, etc." —
                                            // confirmé par log réel, ticket
                                            // 270/apr-5004524 : ce repli
                                            // reconstruisait un JSON minimal
                                            // de zéro (juste status+job_id)
                                            // quand le fichier d'armement
                                            // enrichi n'était pas retrouvé à
                                            // temps par ce battement —
                                            // écrasant tout ce que
                                            // buildArmementPayloadExtra()
                                            // avait déjà écrit. Va chercher
                                            // maintenant les vraies valeurs
                                            // déjà en BD locale (écrites
                                            // correctement à l'armement,
                                            // via construireLivraisonComplete)
                                            // plutôt que de les laisser
                                            // vides.
                                            // ✅ CORRIGÉ (23 sept 2026) — desc/code/type
                                            // ne sont jamais des colonnes BD séparées,
                                            // seulement à l'intérieur de payload_json
                                            // (confirmé dans construirePayloadInterne) —
                                            // les lire depuis là, pas des champs qui
                                            // n'existent pas sur DeliveryRow.
                                            String descHeartbeat = "", codeHeartbeat = "";
                                            int typeHeartbeat = -1;
                                            double presetHeartbeat = 0;
                                            int produitNoHeartbeat = 0;
                                            // ✅ CORRIGÉ (25 sept 2026, demande Paul —
                                            // "pourquoi le battement n'a pas la même
                                            // info?? on a juste à lui donner") —
                                            // trouvé, plus simple que prévu : ce
                                            // battement tourne DANS RegisterTabFragment
                                            // — exactement là où initValidatedProductRow
                                            // vit déjà, rempli au moment de la
                                            // validation (COMPARAISON_TICKET/PRODUIT),
                                            // et encore valide pendant tout le
                                            // RUNNING_FLOWING de cette même livraison.
                                            // Aucune recherche externe nécessaire — lu
                                            // directement, sur this, avant même
                                            // d'essayer la BD (repli conservé pour un
                                            // cas de redémarrage de l'app où ce champ
                                            // ne serait pas encore rempli).
                                            if (initValidatedProductRow != null) {
                                                descHeartbeat = initValidatedProductRow.description != null ? initValidatedProductRow.description : "";
                                                codeHeartbeat = initValidatedProductRow.productCode != null ? initValidatedProductRow.productCode : "";
                                                typeHeartbeat = initValidatedProductRow.productType;
                                                produitNoHeartbeat = initValidatedProductIdx != null ? initValidatedProductIdx + 1 : 0;
                                            }
                                            if (initValidatedPresetL != null) {
                                                presetHeartbeat = initValidatedPresetL;
                                            }
                                            if (descHeartbeat.isEmpty()) {
                                            try {
                                                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbLireProduit =
                                                    new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                                                try {
                                                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow rowExistant =
                                                        dbLireProduit.getByJobId(fJobIdActuel);
                                                    if (rowExistant != null && rowExistant.payloadJson != null
                                                            && !rowExistant.payloadJson.isEmpty()) {
                                                        org.json.JSONObject pj = new org.json.JSONObject(rowExistant.payloadJson);
                                                        descHeartbeat = pj.optString("active_product_description", "");
                                                        codeHeartbeat = pj.optString("active_product_code", "");
                                                        typeHeartbeat = pj.optInt("active_product_type", -1);
                                                        presetHeartbeat = pj.optDouble("preset_requested", 0);
                                                        produitNoHeartbeat = pj.optInt("active_product", 0);
                                                    }
                                                } finally {
                                                    try { dbLireProduit.close(); } catch (Exception ignored) {}
                                                }
                                            } catch (Exception ignoredLireProduit) {}
                                            }
                                            payloadHeartbeat = new org.json.JSONObject();
                                            payloadHeartbeat.put("job_id", fJobIdActuel);
                                            payloadHeartbeat.put("wo_num", fWoNumActuel != null ? fWoNumActuel : "");
                                            payloadHeartbeat.put("wo_id_guid", fWoIdGuidActuel != null ? fWoIdGuidActuel : "");
                                            payloadHeartbeat.put("stopid", fStopIdActuel);
                                            payloadHeartbeat.put("productid", fProductIdActuel);
                                            payloadHeartbeat.put("serial_id", fSerialActuel != null ? fSerialActuel : "");
                                            payloadHeartbeat.put("lcrnode", fNodeActuel);
                                            payloadHeartbeat.put("btmac", fMacActuel);
                                            payloadHeartbeat.put("type", com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_ORIGINAL);
                                            payloadHeartbeat.put("net_l", 0);
                                            payloadHeartbeat.put("gross_l", 0);
                                            org.json.JSONObject payloadCompletHeartbeat = new org.json.JSONObject();
                                            payloadCompletHeartbeat.put("status", "RUNNING_FLOWING");
                                            payloadCompletHeartbeat.put("job_id", fJobIdActuel);
                                            payloadCompletHeartbeat.put("active_product", produitNoHeartbeat);
                                            if (!descHeartbeat.isEmpty()) payloadCompletHeartbeat.put("active_product_description", descHeartbeat);
                                            if (!codeHeartbeat.isEmpty()) payloadCompletHeartbeat.put("active_product_code", codeHeartbeat);
                                            if (typeHeartbeat >= 0) payloadCompletHeartbeat.put("active_product_type", typeHeartbeat);
                                            payloadCompletHeartbeat.put("preset_requested", presetHeartbeat);
                                            payloadHeartbeat.put("payload_complet", payloadCompletHeartbeat.toString());
                                        }
                                        payloadHeartbeat.put("ticket_no", fTicketActuel);
                                        payloadHeartbeat.put("sale_no", fTicketActuel);
                                        payloadHeartbeat.put("backup_ts", System.currentTimeMillis());
                                        payloadHeartbeat.put("sync_status", com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING);
                                        // ✅ CORRIGÉ (21 sept 2026, demande
                                        // Paul — "le même job_id associé à
                                        // deux wo_num différents") — trouvé,
                                        // confirmé par log réel : le
                                        // CONTENU du JSON réutilisé restait
                                        // correct (wo_num jamais réécrit sur
                                        // le repli), mais le NOM DU
                                        // FICHIER utilisait fWoNumActuel —
                                        // relu à CHAQUE battement depuis
                                        // currentWoNum, un champ PARTAGÉ du
                                        // Fragment qui peut dériver si un
                                        // AUTRE deep link change de contexte
                                        // pendant que ce battement continue
                                        // de tourner pour CE job précis. Le
                                        // nom du fichier utilise maintenant
                                        // le wo_num déjà dans le JSON
                                        // (stable, celui d'origine de CE
                                        // job) plutôt que la valeur
                                        // possiblement périmée du champ
                                        // partagé — jamais de deuxième
                                        // fichier sous un autre wo_num pour
                                        // le même job_id.
                                        String woNumPourNomFichier = payloadHeartbeat.optString("wo_num", "");
                                        if (woNumPourNomFichier.isEmpty()) woNumPourNomFichier = fWoNumActuel;
                                        com.pa.lcr.lcp.storage.LocalDeliveryBackup.backupDeliveryAsync(
                                            requireContext().getApplicationContext(), woNumPourNomFichier, fJobIdActuel, payloadHeartbeat);
                                    } catch (Exception ignoredHeartbeatWrite) {}
                                });
                            }
                        } catch (Exception ignoredHeartbeatOuter) {}
                        }
                    }
                }
                if (texteReelementChange) {
                    updateButtons(controller != null ? controller.getState() : null);
                }
                scheduleLogRefresh();
            });
        }

        @Override
        public void onDeliveryFinished(String serialId, String ticketNo, String saleNo,
                                         double netL, double grossL) {
            // ✅ (ajouté 3 août 2026, demande Paul : "on est supposé avoir un backup
            // automatique!!") — déclenchement GARANTI à la vraie fin de livraison,
            // peu importe si btnRetourWO existe/est visible/est cliqué. Réutilise
            // retournerAuWorkOrder() telle quelle (déjà validée) plutôt que de dupliquer
            // sa logique d'assemblage (WO/preset/produit/taxes) — évite toute divergence.
            // Idempotent : retournerAuWorkOrder() fait un UPDATE (pas un doublon INSERT)
            // si la ligne existe déjà pour ce ticket, donc un clic manuel ultérieur sur
            // le même ticket reste sans danger.
            LogBus.api(node, "[AUTO-BACKUP] DELIVERY_DONE ticket=" + ticketNo
                + " — déclenchement automatique retournerAuWorkOrder()");

            // ✅ FIX (4 août 2026, demande Paul — "le n'importe quoi est le 6.9
            // deux fois, un avec delivery-uid=null et un avec 10913") — ce
            // callback se déclenche maintenant réellement (depuis le fix
            // MuxListener de la même session — avant, il ne se déclenchait
            // JAMAIS, donc cette course n'existait pas). Il ignorait
            // complètement ticketNo/netL/grossL déjà capturés au vrai instant
            // de fin de livraison, et appelait retournerAuWorkOrder() qui
            // redérive tout via son propre cache (api_tickSnapshot()) —
            // parfois AVANT que le registre ait fini de mettre à jour son
            // ticket_no interne. Résultat observé : une première insertion
            // avec ticket_no='' (échappe à UNIQUE(wo_num,ticket_no), donc pas
            // dédupliquée), suivie ~87s plus tard d'une deuxième insertion
            // correcte via le poll FSM existant. Ici : on a DÉJÀ ticketNo
            // fiable (capturé au vrai moment de fin) — on attend que le cache
            // du controller le reflète aussi (bornée, best-effort) avant
            // d'appeler retournerAuWorkOrder(), pour que SA propre lecture
            // cache ne tombe plus sur un ticket_no vide.
            safeBg(() -> {
                if (ticketNo != null && !ticketNo.trim().isEmpty() && controller != null) {
                    for (int i = 0; i < 6; i++) {
                        try {
                            com.pa.lcr.lcp.ApiResult snap = controller.api_tickSnapshot();
                            String cachedTicket = null;
                            if (snap != null && snap.data != null) {
                                org.json.JSONObject result = snap.data.optJSONObject("result");
                                cachedTicket = (result != null) ? result.optString("ticket_no", "") : null;
                                if (cachedTicket == null || cachedTicket.isEmpty()) {
                                    org.json.JSONObject tick = snap.data.optJSONObject("tick");
                                    if (tick != null) cachedTicket = tick.optString("ticket_no", "");
                                }
                            }
                            if (ticketNo.equals(cachedTicket)) break; // cache à jour — sûr d'appeler maintenant
                        } catch (Exception ignored) {}
                        try { Thread.sleep(300); } catch (Exception ignored) {}
                    }
                }
                try { ui.post(RegisterTabFragment.this::retournerAuWorkOrder); }
                catch (Exception e) { LogBus.api(node, "[AUTO-BACKUP] ERR: " + safeMsg(e)); }
            });
        }

        @Override
        public void onTicketInfo(String ticketNo, String deliveryUid, boolean isManualTrigger) {
            // ✅ FIX (7 août 2026) — mémorise la dernière valeur connue, pour
            // pouvoir la réappliquer si la vue se recrée avant le prochain push.
            final boolean[] ticketChangePourBoutons = {false};
            if (ticketNo != null && !ticketNo.trim().isEmpty()) {
                boolean ticketVientJusteDetreConnu = !ticketNo.trim().equals(lastKnownTicketNo);
                ticketChangePourBoutons[0] = ticketVientJusteDetreConnu;
                // ✅ AJOUTÉ (27 août 2026, demande Paul — "si je suis
                // actuellement à 95 et que je fais NEW, c'est certain que je
                // vais tomber sur 96... impossible de retomber sur 95 après
                // la livraison") — les tickets doivent toujours progresser,
                // jamais reculer. Un nouveau ticket inférieur ou égal au
                // précédent est un vrai signal d'anomalie — exactement le
                // genre de confusion qu'on a trouvée avec 93/94 aujourd'hui.
                // Détecte, journalise clairement — ne bloque rien
                // automatiquement (le vrai registre a le dernier mot), mais
                // rend l'anomalie visible immédiatement plutôt que de la
                // découvrir après coup dans Dataverse.
                if (ticketVientJusteDetreConnu && lastKnownTicketNo != null && !lastKnownTicketNo.trim().isEmpty()) {
                    try {
                        long ancien = Long.parseLong(lastKnownTicketNo.trim());
                        long nouveau = Long.parseLong(ticketNo.trim());
                        if (nouveau <= ancien) {
                            LogBus.api(node, "[TICKET-ANOMALIE] Nouveau ticket=" + nouveau
                                + " <= ancien ticket connu=" + ancien + " — les tickets doivent toujours "
                                + "progresser, ceci est suspect (lecture transitoire fausse probable, "
                                + "voir incident 93/94 du 27 août)");
                        }
                    } catch (NumberFormatException ignored) {
                        // Non-numérique (ex: horodatage de repli sur registre réinitialisé) — pas comparable, ignoré.
                    }
                }
                lastKnownTicketNo = ticketNo;
                // ✅ AJOUTÉ (25 août 2026, demande Paul — "le scan est
                // terminé mais je n'ai toujours pas de mappage avec le
                // produit livré du dernier ticket") — trouvé : l'ordre des
                // sections d'init est REGISTRE→PRODUIT→PRESET→LIVE→
                // RETOUR_WO — le scan (section PRODUIT) tourne AVANT que
                // le ticket ne soit connu (résolu seulement à RETOUR_WO,
                // via ce callback). lastKnownTicketNo était donc encore
                // null au moment du scan, empêchant tout repli "dernier
                // ticket" de fonctionner. Dès que le ticket devient
                // vraiment connu ici, on relance la correspondance produit
                // (pas un nouveau scan — juste réappliquer sur le cache déjà
                // peuplé, via applierDescriptionsProduits() déjà corrigée
                // aujourd'hui pour ce genre de repli).
                if (ticketVientJusteDetreConnu && serialFromArgs != null && !serialFromArgs.trim().isEmpty()) {
                    // ✅ CORRIGÉ (26 août 2026, demande Paul) — plus de
                    // relance du tout si le produit est déjà résolu avec
                    // succès pour cette session de tab. Une fois établi, il
                    // ne change pas d'un ticket à l'autre sur le même camion.
                    if (produitDejaResoluPourCetteSession) {
                        // rien à faire — déjà résolu, aucune re-vérification nécessaire
                    } else if (!etatLivraisonActiveDetecte("onTicketInfo")) {
                        LogBus.api(node, "[PRODUIT-CACHE] ticket maintenant connu (" + ticketNo
                                + ") — relance de la correspondance produit");
                        applierDescriptionsProduits(serialFromArgs.trim(), node);
                    }
                }
            }
            ui.post(() -> {
                if (!isAdded() || getView() == null) return;
                afficherTicketEtSaleNumberAvecSoulignement(ticketNo);
                if (txtDeliveryUid != null) txtDeliveryUid.setText("Delivery UID : " + (deliveryUid == null ? "—" : deliveryUid));
                ensureSerialVisibleThrottled();
                refreshDelCodeFromTickSnapshotThrottled();
                // ✅ CORRIGÉ (28 août 2026, demande Paul — "juste le
                // heartbeat de la connexion") — trouvé : ce callback,
                // partagé entre un vrai Status(B) manuel ET le simple
                // keep-alive automatique (qui tourne même à l'idle,
                // 5s→60s), déclenchait updateButtons() (donc une lecture
                // BD complète pour btnRetourWO) SANS CONDITION à chaque
                // appel — confirmé par log réel : 42 appels dans une seule
                // session courte. Ne déclenche plus updateButtons() que si
                // c'est un vrai déclenchement manuel (Status B, entrée de
                // tab) OU si le ticket a réellement changé — jamais pour
                // un simple ping keep-alive qui ne change rien.
                if (isManualTrigger || ticketChangePourBoutons[0]) {
                    updateButtons(controller != null ? controller.getState() : null);
                }
            });
            // ✅ onTicketInfo est un push déjà fiable (via requestStatus()) — brancher
            // la recherche WO/cumul ici aussi, en plus du polling explicite de
            // rechercherWoDepuisRegistre(), pour une détection plus robuste.
            if (ticketNo != null && !ticketNo.isEmpty()) {
                // ✅ (ajouté 3 août 2026) — consommer le flag une seule fois : si ce
                // onTicketInfo() suit un requestStatus() explicite (tab-entry/Status(B)),
                // autoriser la recherche complète pour CET appel seulement; sinon (push
                // ambiant du polling live), rester local-only.
                final boolean allowFull = fullTicketSearchArmed;
                fullTicketSearchArmed = false;
                // ✅ La cascade complète (allowFull=true) tourne sur remoteSearchExecutor,
                // JAMAIS sur bg — voir commentaire sur le champ remoteSearchExecutor.
                // Le cas local-only (allowFull=false, largement plus fréquent) reste sur
                // bg, rapide et sans risque de blocage.
                java.util.concurrent.ExecutorService target = allowFull ? remoteSearchExecutor : bg;
                target.execute(() -> {
                    try { lookupWoForTicket(ticketNo, allowFull); }
                    catch (Exception e) { LogBus.api(node, "[WO-DETECT] ERR (onTicketInfo): " + safeMsg(e)); }
                    // ✅ FIX (2026-07-29) : repli sur la BD locale quand delivery_uid
                    // arrive null.
                    //
                    // delivery_uid n'est PAS lu du registre ni stocké en colonne : il est
                    // calculé par DeliveryController comme
                    //     lastNumeroLivraison + "-" + ticketNo
                    // où lastNumeroLivraison (= le numéro de WO) est un champ volatile
                    // en mémoire, assigné uniquement dans api_deliveryOneShotStart().
                    // Dès que le controller est recréé — ce que fait toute reconnexion
                    // BT/USB après diagnostic — ce champ repart à null et l'UI affichait
                    // "Delivery UID : —" alors que le ticket_no, lui, survivait
                    // (il vient du registre via readTicketNo23()).
                    //
                    // La donnée est pourtant entièrement reconstructible : la BD locale
                    // associe déjà ticket_no → wo_num. On refait donc le même calcul.
                    if (deliveryUid != null && !deliveryUid.trim().isEmpty()) return;
                    // ✅ FIX (7 août 2026, demande Paul — "le tab a vu le
                    // registre mais n'a pas terminé sa validation") — trouvé
                    // en creusant : ce bloc de repli se relance à CHAQUE
                    // requestStatus() (toutes les 5s au minimum, via le
                    // keep-alive), pour toujours le MÊME ticket déjà terminé
                    // — puisque lastNumeroLivraison ne se repeuple jamais
                    // pour un ticket qui n'est pas UNE NOUVELLE livraison en
                    // cours. Avant ce fix : re-frappe la BD SQLite depuis le
                    // disque à chaque cycle, indéfiniment, pour un résultat
                    // qui ne changera jamais. Mis en cache une fois résolu —
                    // ne relance la reconstruction que si le ticket change.
                    if (ticketNo.equals(lastUidReconstructedForTicket) && lastUidReconstructedValue != null) {
                        // ✅ Déjà calculé pour ce ticket — pas besoin de refaire le calcul,
                        // mais on réapplique quand même la valeur à la vue actuelle, au cas
                        // où celle-ci vient d'être recréée et affiche encore "—".
                        final String fCachedUid = lastUidReconstructedValue;
                        ui.post(() -> {
                            if (!isAdded() || getView() == null) return;
                            if (txtDeliveryUid != null) txtDeliveryUid.setText("Delivery UID : " + fCachedUid);
                        });
                        return;
                    }
                    String uidRecupere = null;
                    String origine = "";
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbUid = null;
                    try {
                        dbUid = new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow row =
                            dbUid.getByTicketNo(ticketNo);
                        if (row != null && row.woNum != null && !row.woNum.trim().isEmpty()) {
                            uidRecupere = row.woNum.trim() + "-" + ticketNo.trim();
                            origine = "BD locale";
                        }
                    } catch (Exception e) {
                        LogBus.api(node, "[UID] repli BD ERR: " + safeMsg(e));
                    } finally {
                        // ✅ Toute connexion SQLite fermée en finally (règle projet —
                        // voir les fuites corrigées le 24 juillet dans ce fichier).
                        if (dbUid != null) { try { dbUid.close(); } catch (Exception ignored) {} }
                    }
                    // ✅ FIX (7 août 2026, demande Paul — "mets-le en
                    // deuxième si la BD est vierge") — repositionné en 2e
                    // position (juste après la recherche par ticket exact,
                    // avant les replis suivants qui dépendent tous de la BD
                    // locale — inutiles si elle est vraiment vide). Les
                    // fichiers filgo_livraison_*.json SURVIVENT à une BD
                    // vierge (réinstallation, BD corrompue) — c'est leur
                    // raison d'être — donc les vérifier tôt évite d'attendre
                    // deux tentatives DB vouées à l'échec sur ce scénario.
                    if (uidRecupere == null && serialFromArgs != null && !serialFromArgs.trim().isEmpty()) {
                        try {
                            String woFromJson = com.pa.lcr.lcp.storage.LocalDeliveryBackup
                                    .findMostRecentWoForSerialFromJsonBackups(requireContext(), serialFromArgs.trim());
                            if (woFromJson != null && !woFromJson.trim().isEmpty()) {
                                uidRecupere = woFromJson.trim() + "-" + ticketNo.trim();
                                origine = "backup JSON (Téléchargements)";
                            }
                        } catch (Exception e) {
                            LogBus.api(node, "[UID] repli backup JSON ERR: " + safeMsg(e));
                        }
                    }
                    // Ensuite : le WO courant en mémoire. Moins fiable que la
                    // BD (aucune garantie que currentWoNum corresponde à CE ticket —
                    // il peut encore pointer la livraison précédente), donc utilisé
                    // seulement si rien trouvé jusqu'ici, et journalisé distinctement.
                    if (uidRecupere == null) {
                        String wo = currentWoNum;
                        if (wo != null && !wo.trim().isEmpty()) {
                            uidRecupere = wo.trim() + "-" + ticketNo.trim();
                            origine = "WO courant (mémoire)";
                        }
                    }
                    // ✅ FIX (7 août 2026, demande Paul — "27 livraisons dans
                    // l'écran Livraisons, WO correct, mais rien affiché ici,
                    // pourquoi?") — trouvé : les replis précédents cherchent
                    // soit CE ticket exact (échoue si jamais retourné au WO),
                    // soit currentWoNum en mémoire (vide après une reconnexion —
                    // voir "currentWoNum vide" dans les logs). Ce repli-ci
                    // regarde "la dernière livraison connue pour CE #série" dans
                    // la BD — le même filet de sécurité déjà utilisé par le
                    // bouton "Retour au WO" (getLastDeliveryForSerial), en
                    // dernier recours ici puisqu'il ne sert à rien sur une BD
                    // vraiment vierge (déjà couvert par le repli JSON ci-dessus).
                    if (uidRecupere == null && serialFromArgs != null && !serialFromArgs.trim().isEmpty()) {
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbFallback2 = null;
                        try {
                            dbFallback2 = new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow lastRow =
                                    dbFallback2.getLastDeliveryForSerial(serialFromArgs.trim());
                            if (lastRow != null && lastRow.woNum != null && !lastRow.woNum.trim().isEmpty()) {
                                uidRecupere = lastRow.woNum.trim() + "-" + ticketNo.trim();
                                origine = "dernière livraison connue pour ce #série (BD)";
                            }
                        } catch (Exception e) {
                            LogBus.api(node, "[UID] repli dernière livraison BD ERR: " + safeMsg(e));
                        } finally {
                            if (dbFallback2 != null) { try { dbFallback2.close(); } catch (Exception ignored) {} }
                        }
                    }
                    if (uidRecupere == null) {
                        LogBus.api(node, "[UID] aucun WO trouvé pour ticket=" + ticketNo
                                + " — delivery_uid reste vide");
                        return;
                    }
                    final String fUid = uidRecupere;
                    final String fOrigine = origine;
                    lastUidReconstructedForTicket = ticketNo;
                    lastUidReconstructedValue = fUid;
                    LogBus.api(node, "[UID] delivery_uid reconstruit=" + fUid + " (" + fOrigine + ")");
                    ui.post(() -> {
                        if (!isAdded() || getView() == null) return;
                        if (txtDeliveryUid != null)
                            txtDeliveryUid.setText("Delivery UID : " + fUid);
                    });
                });
            }
        }

        @Override
        public void onDiagnosticReset(String woNum, double netBeforeL, double grossBeforeL) {
            // ✅ Réintégré (24 juillet 2026) — confirmé par Paul : correction
            // automatique sur détection du bit 0x0040 (retours de pulseur) doit
            // être persistée localement ET synchronisée vers Dataverse.
            // net_l/gross_l = 0 volontairement (aucune livraison réelle n'a eu lieu
            // — ne doit JAMAIS s'additionner au total cumulé du WO dans
            // rafraichirCumulWo()). Les vraies valeurs résiduelles vont dans
            // delta_net_l/delta_gross_l, à des fins d'audit uniquement.
            safeBg(() -> {
                try {
                    android.content.Context ctx = getContext();
                    if (ctx == null) return;
                    String fWoNum = (woNum != null && !woNum.isEmpty()) ? woNum : "MAINTENANCE";
                    String ticketNoForUid = lastTicketDetected != null ? lastTicketDetected : "";
                    String deliveryUid = fWoNum + "-RESET-" + System.currentTimeMillis();

                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb db =
                        new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(ctx);
                    try {
                        android.content.ContentValues cv = new android.content.ContentValues();
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_WO_NUM, fWoNum);
                        // ✅ AJOUTÉ (26 août 2026, demande Paul — "si on a le
                        // delivery-uid on devrait aussi avoir le wo guid") —
                        // currentWoIdGuid déjà maintenu au niveau de la classe.
                        if (currentWoIdGuid != null && !currentWoIdGuid.isEmpty()) {
                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_WO_ID_GUID, currentWoIdGuid);
                        }
                        // ✅ AJOUTÉ (9 oct 2026, demande Paul) — stopid / productid, même règle
                        // que le GUID du WO juste au-dessus (jamais écrits vides par-dessus).
                        if (!getCurrentStopId().isEmpty()) {
                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_STOPID, getCurrentStopId());
                        }
                        if (!getCurrentProductId().isEmpty()) {
                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_PRODUCTID, getCurrentProductId());
                        }
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SERIAL_ID,
                            serialFromArgs != null ? serialFromArgs : "");
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_LCRNODE, node);
                        // ✅ AJOUTÉ (27 août 2026, demande Paul — "si on a
                        // l'adresse mac du BT on le veut aussi")
                        String macDiag = extraireMacDuTransportKey();
                        if (macDiag != null) {
                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_BTMAC, macDiag);
                        }
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TICKET_NO, ticketNoForUid);
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TYPE, "DIAGNOSTIC_RESET");
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SOURCE, "REGISTRE");
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_NET_L,   0.0);
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_GROSS_L, 0.0);
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_DELTA_NET_L,   netBeforeL);
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_DELTA_GROSS_L, grossBeforeL);
                        long id = db.insertDelivery(cv);
                        LogBus.api(node, "[DIAGNOSTIC-RESET] persisté id=" + id
                            + " wo=" + fWoNum + " netAvant=" + netBeforeL + " grossAvant=" + grossBeforeL);
                    } finally {
                        try { db.close(); } catch (Exception ignored) {}
                    }

                    // ✅ Mettre en file pour Dataverse — même mécanisme que les
                    // livraisons normales (DeliverySyncWorker/WorkOrderUpdater).
                    // ✅ FIX : marqué "consolidated" — sinon DeliverySyncWorker
                    // traiterait cet item avec patchSummary() (écrase tout le champ
                    // avec net=0/gross=0, puisque ceci n'est qu'un enregistrement de
                    // reset, pas une vraie livraison), effaçant l'historique complet
                    // du WO au lieu de le préserver.
                    org.json.JSONObject payload = new org.json.JSONObject();
                    payload.put("consolidated", true);
                    payload.put("workOrderId", currentWoIdGuid != null ? currentWoIdGuid : "");
                    payload.put("woNum", fWoNum);
                    payload.put("deliveryUid", deliveryUid);
                    payload.put("diagnosticReset", true);
                    payload.put("preDeliveryNet", netBeforeL);
                    payload.put("preDeliveryGross", grossBeforeL);

                    com.pa.lcrdemo.dataverse.DeliveryResultQueueDb queueDb =
                        new com.pa.lcrdemo.dataverse.DeliveryResultQueueDb(ctx);
                    try {
                        queueDb.upsertPending(deliveryUid, payload.toString());
                    } finally {
                        try { queueDb.close(); } catch (Exception ignored) {}
                    }
                    com.pa.lcrdemo.dataverse.DeliverySyncScheduler.triggerNow(ctx);
                } catch (Exception e) {
                    LogBus.api(node, "[DIAGNOSTIC-RESET] ERR: " + safeMsg(e));
                }
            });
        }
    };

    private final LogBus.Listener logListener = e -> {
        if (e == null) return;
        if (e.node != node) return;
        scheduleLogRefresh();
    };

    private final BroadcastReceiver usbStateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String a = intent.getAction();
            if (a == null) return;
            if (UsbReceiver.ACTION_USB_READY.equals(a)) {
                attemptAttachIfPossible(false);
            } else if (UsbReceiver.ACTION_USB_DETACHED.equals(a)) {
                try {
                    if (tabTransportKey != null && (tabTransportKey.toUpperCase(Locale.ROOT).startsWith("BT:")
                            || tabTransportKey.toUpperCase(Locale.ROOT).startsWith("TCP:"))) {
                        LogBus.api(node, "USB detached ignored (TAB sur " + tabTransportKey + ")");
                        return;
                    }
                } catch (Exception ignored) {}
                detachUiListenerSafe();
                controller = null;
                starting = false;
                ticketPendingFlag = -1;
                ui.post(() -> {
                    if (!isAdded() || getView() == null) return;
                    if (txtSerialId != null) txtSerialId.setText("#Série : " + ((serialFromArgs != null && !serialFromArgs.trim().isEmpty()) ? serialFromArgs : "—"));
                    if (txtTicketPending != null) txtTicketPending.setText("Ticket pending : —");
                    if (txtTicketNo != null) txtTicketNo.setText("Ticket Number : —");
                    if (txtDeliveryUid != null) txtDeliveryUid.setText("Delivery UID : —");
                    if (txtLive != null) txtLive.setText("LIVE: (en attente)");
                    if (txtQtyNet != null) txtQtyNet.setText("NET: 0.0");
                    if (txtQtyGross != null) txtQtyGross.setText("GROSS: 0.0");
                    updateButtons(null);
                });
            }
        }
    };

    @Override
    public void onAttach(@NonNull Context context) {
        super.onAttach(context);
        Bundle a = getArguments();
        if (a != null) {
            node = a.getInt(ARG_NODE, 250);
            from = a.getInt(ARG_FROM, 255);
            serialFromArgs = a.getString(ARG_SERIAL, null);
            transportFromArgs = a.getString(ARG_TRANSPORT, null);
            if (transportFromArgs != null && !transportFromArgs.trim().isEmpty()) {
                tabTransportKey = transportFromArgs.trim();
                String up = tabTransportKey.toUpperCase(Locale.ROOT);
                tabMediaShort = up.startsWith("BT:") ? "BT" : (up.startsWith("USB") ? "USB" : (up.startsWith("TCP:") ? "TCP" : tabMediaShort));
            }
        }
        usbManager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
    }

    @Override
    public void onStart() {
        super.onStart();
        LogBus.addListener(logListener);
        IntentFilter f = new IntentFilter();
        f.addAction(UsbReceiver.ACTION_USB_READY);
        f.addAction(UsbReceiver.ACTION_USB_DETACHED);
        // ✅ Android 14+ (API 34+) exige RECEIVER_NOT_EXPORTED ou RECEIVER_EXPORTED
        // Ce receiver écoute des broadcasts internes à l'APK — RECEIVER_NOT_EXPORTED
        // Android 9-13 : registerReceiver(receiver, filter) — sans flag
        // Android 14+  : registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            requireContext().registerReceiver(usbStateReceiver, f,
                Context.RECEIVER_NOT_EXPORTED);
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            requireContext().registerReceiver(usbStateReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            requireContext().registerReceiver(usbStateReceiver, f);
        }
        }
    }

    @Override
    public void onStop() {
        detachUiListenerSafe();
        LogBus.removeListener(logListener);
        try { requireContext().unregisterReceiver(usbStateReceiver); } catch (Exception ignored) {}
        super.onStop();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (!surveillanceLiaisonActive) {
            surveillanceLiaisonActive = true;
            try { ui.postDelayed(surveillanceLiaisonRun, 1000L); } catch (Throwable ignoredSl) {}
        }
        // ✅ Toujours réattacher le uiListener si nécessaire au retour du tab
        // onStop() détache le listener — onResume() doit le réattacher
        // Android 9-15 : même comportement — le listener est un callback direct,
        //                pas un broadcast, il doit être réattaché à chaque onResume()
        if (!attemptedAutoAttachOnce) {
            attemptedAutoAttachOnce = true;
            ui.post(() -> attemptAttachIfPossible(true));
        } else {
            // Deuxième visite ou retour d'arrière-plan — réattacher si listener absent
            ui.post(() -> {
                if (!uiListenerAttached && controller != null) {
                    attachUiListenerIfNeeded();
                }
                attemptAttachIfPossible(false);
            });
        }
        // ✅ Toujours vérifier si livraison PENDING à afficher quand le tab devient visible
        ui.postDelayed(() -> checkPendingDeliveryForThisRegister(), 800);
        // ✅ Rafraîchir le cumul WO au retour dans le tab
        ui.postDelayed(() -> rafraichirCumulWo(), 600);
        // Si pas de WO préfillé par deep link — chercher via ticket_no du registre
        ui.postDelayed(() -> {
            if (currentWoNum == null || currentWoNum.isEmpty()) {
                rechercherWoDepuisRegistre();
            }
        }, 1200);

        // ✅ Si controller existe et io mort → diagnostic au moment où on arrive dans le tab
        ui.postDelayed(() -> {
            if (!isAdded() || getView() == null) return;
        }, 500);
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        // ✅ FIX CRITIQUE (6 août 2026, demande Paul — "regarde ce log et
        // dis-moi ce qui cloche" — chaque ligne apparaissait dupliquée,
        // certaines 4 fois au même timestamp) — trouvé : onDestroyView()
        // (le vrai cycle de vie Android, déclenché à chaque recréation de
        // vue — rotation, transaction de fragment, etc.) ne détachait
        // JAMAIS uiListener du MuxListener partagé dans
        // RegisterSessionManager. detachUiListenerSafe() existait déjà à 3
        // autres endroits (bouton retour, erreur de connexion, etc.) mais
        // pas ici — le plus fondamental. Chaque recréation de vue ajoutait
        // donc un NOUVEAU listener sans jamais retirer l'ancien, qui
        // continuait de recevoir chaque événement — d'où la duplication qui
        // s'accumulait au fil du temps (2x, puis 4x, etc.).
        surveillanceLiaisonActive = false;
        liaisonPerdueCas = 0; liaisonPerdueDepuisMs = 0L;
        try { detachUiListenerSafe(); } catch (Exception ignored) {}
        try { ui.removeCallbacksAndMessages(null); } catch (Exception ignored) {}
        try { bg.shutdownNow(); } catch (Exception ignored) {}
        try { remoteSearchExecutor.shutdownNow(); } catch (Exception ignored) {}
        controller = null;
        attemptedAutoAttachOnce = false;  // ← ajouter cette ligne
    }
    // ✅ AJOUTÉ (6 nov 2026, demande Paul) — ÉCRAN SIMPLIFIÉ CHAUFFEUR (SimplifiedDriverOverlay).
    // Surcouche en lecture posée par-dessus cet onglet ; elle ne modifie rien ici. Seuls ces accès
    // lui sont donnés : WO courant, état du média, et la demande de permission micro (message
    // vocal de la demande de support).
    String getWoNumPourSimplifie() { return currentWoNum; }
    boolean isMediaReadyPourSimplifie() { return tabMediaReady || sessionVivantePourSimplifie(); }

    /**
     * ✅ AJOUTÉ (11 nov 2026, demande Paul — « en running_flowing, je perds le BT : aucun message ; dès que le BT revient
     * tout se remet à jour. Je veux un message : arrête le flow et vérifie la connexion BT ») — vrai si le lien de CE
     * registre n'est plus ouvert (transport fermé / en erreur) ou si plus aucun tick live n'arrive depuis longtemps.
     */
    /**
     * ✅ FIX (11 nov 2026, demande Paul — précisé : « ce n'est pas le BT de la tablette, c'est le BT (Parani) du registre
     * qui est déconnecté ») — « BT(OFF) » laissait croire que le Bluetooth de la tablette était éteint. Si l'adaptateur BT de
     * la tablette est actif, on dit ce qui est vrai : lien avec le registre perdu, Bluetooth actif. Les mots « (OFF) » et
     * « reconnect requis » sont conservés (l'écran simplifié et les tests les reconnaissent).
     */
    private String libelleHorsLigne() {
        try {
            if ("BT".equals(tabMediaShort)) {
                android.bluetooth.BluetoothAdapter ad = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
                if (ad != null && ad.isEnabled()) {
                    return "BT(OFF) — Bluetooth du registre (Parani) injoignable : débranché, hors de portée ou interférence — reconnect requis";
                }
                return "BT(OFF) — Bluetooth de la tablette éteint — reconnect requis";
            }
        } catch (Throwable ignored) {}
        return tabMediaShort + "(OFF) — reconnect requis";
    }

    /** Ancien appel de l'écran simplifié : sans effet. Le tab écrit lui-même le diagnostic dans son LIVE (evaluerLiaisonLive). */
    void marquerLiaisonPerdueLive(int cas) { }

    private String texteLiaisonPerdue(int cas) {
        return cas == 1
            ? "LIVE: ⚠️ Bluetooth connecté mais le registre ne répond pas — le dernier état connu n'est plus fiable — reconnect requis"
            : "LIVE: ⚠️ Bluetooth du registre injoignable";
    }

    /**
     * Surveillance de la liaison PENDANT une livraison (lecture seule, aucune commande au registre, aucun effet sur le tick).
     * 1 = le Bluetooth (Parani) est connecté mais le contrôleur a déclaré le REGISTRE muet (DISCONNECTED après des timeouts
     * du cycle) ; 2 = le Bluetooth du registre est INJOIGNABLE (lien fermé : débranché, hors de portée, interférence).
     * Le silence normal en pause (le registre ne répond qu'au cycle RUNNING_FLOWING) n'est PAS une perte : seul un lien fermé
     * ou un contrôleur réellement DISCONNECTED compte. Confirmé sur 2 s. Écrit le diagnostic dans le LIVE ; le restaure au retour.
     */
    private void evaluerLiaisonLive() {
        if (!isAdded() || getView() == null || txtLive == null) return;
        DeliveryController dc = controller;
        com.pa.lcr.lcp.DeliveryState st = dc != null ? dc.getState() : null;
        if (st == com.pa.lcr.lcp.DeliveryState.RUNNING_FLOWING || st == com.pa.lcr.lcp.DeliveryState.RUNNING_PAUSED) {
            livraisonVue = true;
        } else if (st != null && st != com.pa.lcr.lcp.DeliveryState.DISCONNECTED && st != com.pa.lcr.lcp.DeliveryState.ERROR) {
            livraisonVue = false;   // ENDING, ENDED, IDLE, CONNECTED… : plus de livraison en cours
        }
        long nowMs = android.os.SystemClock.elapsedRealtime();
        boolean flowingMaintenant = st == com.pa.lcr.lcp.DeliveryState.RUNNING_FLOWING;
        boolean flowingAvant = etatPrecedentLiaison == com.pa.lcr.lcp.DeliveryState.RUNNING_FLOWING;
        etatPrecedentLiaison = st;
        // Le chrono de silence repart à l'entrée en RUNNING_FLOWING, pendant un scan/impression (le battement s'arrête alors
        // légitimement) et quand le tab n'est pas au premier plan (son écouteur est détaché : il ne reçoit rien).
        if ((flowingMaintenant && !flowingAvant) || !isResumed()
                || (dc != null && (dc.scanInProgress || dc.printInProgress))) {
            dernierSignalVivantMs = nowMs;
        }
        int brut = 0;
        if (livraisonVue) {
            try {
                String k = tabTransportKey;
                if (k != null && !k.trim().isEmpty()) {
                    com.pa.lcr.lcp.transport.TransportIo io = com.pa.lcr.lcp.transport.MediaTransportManager
                        .get(requireContext().getApplicationContext()).getByKey(k.trim());
                    if (io == null || !io.isOpen()) brut = 2;
                    else if (st == com.pa.lcr.lcp.DeliveryState.DISCONNECTED) brut = 1;
                    // Lien ouvert, état encore RUNNING_FLOWING (pause NON confirmée) mais plus aucune lecture du registre :
                    // il ne répond plus au cycle. En pause confirmée (RUNNING_PAUSED) ce critère ne s'applique jamais.
                    else if (flowingMaintenant && nowMs - dernierSignalVivantMs > SILENCE_FLOWING_MS) brut = 1;
                }
            } catch (Throwable ignoredLk) {}
        }
        long now = nowMs;
        int nouveau;
        if (brut == 0) {
            liaisonPerdueDepuisMs = 0L;
            nouveau = 0;
        } else {
            if (liaisonPerdueDepuisMs == 0L) liaisonPerdueDepuisMs = now;
            nouveau = (now - liaisonPerdueDepuisMs >= 2000L) ? brut : liaisonPerdueCas;
        }
        if (nouveau == liaisonPerdueCas) return;
        liaisonPerdueCas = nouveau;
        if (nouveau != 0) {
            txtLive.setText(texteLiaisonPerdue(nouveau));
            try { LogBus.api(node, "[PERTE-EN-LIVRAISON] " + (nouveau == 1
                ? "Bluetooth connecté mais le registre ne répond pas" : "Bluetooth du registre (Parani) injoignable")
                + " — message affiché, aucune action automatique sur le lien pendant la livraison"); } catch (Throwable ignoredLb) {}
        } else {
            String l = lastLiveText;
            txtLive.setText(l != null && !l.isEmpty() ? l : "LIVE: CONNECTED - Ready");
            try { LogBus.api(node, "[PERTE-EN-LIVRAISON] liaison rétablie — LIVE restauré, la livraison reprend à l'état réel du registre"); } catch (Throwable ignoredLb) {}
        }
    }

    /** 0 = liaison correcte ; 1 / 2 = voir evaluerLiaisonLive(). Décidé par le tab, écrit dans son LIVE, lu par l'écran simplifié. */
    int etatLiaisonPourSimplifie() { return liaisonPerdueCas; }

    boolean liaisonPerduePourSimplifie() { return etatLiaisonPourSimplifie() != 0; }

    /** ✅ AJOUTÉ (17 nov 2026, demande Paul) — raison « produit demandé absent du registre » (null = aucune erreur). Lecture seule. */
    String produitIntrouvableRaisonPourSimplifie() { return produitDeepLinkIntrouvableRaison; }

    /** Produit du registre choisi EXPRESSÉMENT par le chauffeur (appui long + mot de passe) : seul cas où une non-concordance avec le deeplink est tolérée. */
    private volatile String produitChoisiParChauffeur = null;

    /** Vrai si le produit RÉEL du registre diffère de celui demandé par le deeplink / FieldService (ou n'a pu être vérifié). */
    boolean produitDifferentDuDeeplink() {
        try {
            String wo = currentWoNum != null ? currentWoNum : "";
            String reel = produitRegistreReel(wo);
            if (reel.isEmpty()) return false;
            if (reel.startsWith(PRODUIT_NON_VERIFIE)) return true;
            return SimplifiedUiState.comparerProduit(wo, reel) == SimplifiedUiState.PRODUIT_DIFFERENT;
        } catch (Exception e) { return false; }
    }

    /** Marqueur : le sélecteur ne montre que le texte du deeplink et le produit réel du registre est inconnu. */
    static final String PRODUIT_NON_VERIFIE = "\u0001NON_VERIFIE";

    /**
     * ✅ AJOUTÉ (19 nov 2026, demande Paul — logs 18:49:50 : après reconnexion, « registre="propane : 100" » = le texte du
     * DEEPLINK posé dans le sélecteur par prefillFromDeepLink ; la comparaison se faisait donc avec elle-même et la
     * livraison s'est armée sans boucle ni imputabilité). Retourne le libellé RÉEL du produit du registre :
     * - le texte du sélecteur s'il correspond à un libellé de la table du registre ;
     * - sinon (sélecteur = texte du deeplink) : le produit validé à l'init, ou l'unique produit de la table ;
     * - sinon PRODUIT_NON_VERIFIE si la table est connue (jamais de fausse concordance) ;
     * - table inconnue (banc non scanné) : le texte du sélecteur, comportement inchangé.
     */
    // ✅ AJOUTÉ (21 déc 2026, demande Paul — « le produit n'est pas rafraîchi, il doit afficher le produit pas le idx ») — après un
    // NEW_C, startNewDeliveryCFromDeepLink() pose dans le sélecteur le produit tel que reçu (« 1 », un simple numéro) ; l'écran
    // simplifié affichait donc « 1 » au lieu du libellé. Si le sélecteur ne contient qu'un numéro, on retrouve le libellé complet
    // (numéro, description, code, type) dans la table du registre déjà lue pour ce #série + node — même ligne sans description incluse
    // (ex. « 4 [Aucun] »). Aucune lecture du registre : cache local seulement. Introuvable → texte d'origine, comme avant.
    private String libelleProduitPourNumero(String spin) {
        try {
            if (spin == null || !spin.matches("\\d{1,2}") || serialFromArgs == null) return null;
            int idx = Integer.parseInt(spin);
            com.pa.lcr.lcp.storage.RegisterProductStore st = new com.pa.lcr.lcp.storage.RegisterProductStore(requireContext());
            for (com.pa.lcr.lcp.storage.RegisterProductStore.Row r : st.getAll(serialFromArgs.trim(), node)) {
                if (r.noteIdx == idx) return r.toSpinnerLabel();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    String produitRegistreReel(String woNum) {
        String spin = (spnProduct != null && spnProduct.getText() != null) ? spnProduct.getText().toString().trim() : "";
        String libelleNum = libelleProduitPourNumero(spin);
        if (libelleNum != null && !libelleNum.isEmpty()) spin = libelleNum;
        try {
            java.util.List<String> table = produitsRegistrePourSimplifie();
            if (table.isEmpty()) return spin;
            if (spin.isEmpty() || table.contains(spin)) return spin;
            String n = SimplifiedUiState.norm(spin);
            String dem = SimplifiedUiState.norm(SimplifiedUiState.getProduitDemande(woNum));
            String fs = SimplifiedUiState.norm(SimplifiedUiState.getFsProduitDesc(woNum));
            boolean texteDuDeeplink = !n.isEmpty() && (n.equals(dem) || n.equals(fs));
            if (!texteDuDeeplink) return spin;
            com.pa.lcr.lcp.storage.RegisterProductStore.Row v = initValidatedProductRow;
            if (v != null && v.description != null && !v.description.trim().isEmpty()) return v.toSpinnerLabel();
            if (table.size() == 1) return table.get(0);
            return PRODUIT_NON_VERIFIE;
        } catch (Exception e) { return spin; }
    }

    /**
     * ✅ AJOUTÉ (17 nov 2026, demande Paul) — porte d'armement : null = on peut armer ; sinon raison du refus.
     * Refuse si le produit du registre ne concorde pas avec le produit demandé par le deeplink, sauf choix express du chauffeur.
     * Inconnu / pas de produit demandé => ne bloque pas (on ne casse rien sur une comparaison incertaine).
     */
    public String raisonProduitNonConcordant(String woNum) {
        try {
            String label = produitRegistreReel(woNum);
            if (label.isEmpty()) return null;
            if (label.startsWith(PRODUIT_NON_VERIFIE)) {
                // Pas de preuve de concordance (voir produitRegistreReel) : on ne laisse pas passer en silence.
                return "Le produit du registre n’a pas pu être vérifié (demandé : " + descriptionProduitDemandePourSimplifie() + ")";
            }
            if (produitChoisiParChauffeur != null && produitChoisiParChauffeur.equals(label)) return null;
            if (SimplifiedUiState.comparerProduit(woNum, label) != SimplifiedUiState.PRODUIT_DIFFERENT) return null;
            String dem = SimplifiedUiState.getFsProduitDesc(woNum);
            if (dem == null || dem.isEmpty()) dem = SimplifiedUiState.getProduitDemande(woNum);
            return "Le produit du registre (" + label + ") ne correspond pas au produit demandé (" + dem + ")";
        } catch (Exception e) { return null; }
    }

    /** Annulation depuis l'écran simplifié : seulement si NET et GROSS = 0. Même confirmation et même chemin que le bouton du tab. */
    void annulerPourSimplifie() {
        try {
            if (parseDisplayNet() > 0.0 || parseDisplayGross() > 0.0) {
                android.widget.Toast.makeText(requireContext(), "Impossible d'annuler — du volume a été livré. Terminez la livraison.", android.widget.Toast.LENGTH_LONG).show();
                return;
            }
            LogBus.api(node, "[ACTION-CLIC] ANNULER (écran simplifié, NET=0)");
            new android.app.AlertDialog.Builder(requireContext())
                .setTitle("Confirmer l'annulation")
                .setMessage("Aucun volume livré. La livraison sera annulée et le registre réinitialisé.")
                .setPositiveButton("Annuler la livraison", (d, w) -> annulerLivraison())
                .setNegativeButton("Continuer", null)
                .show();
        } catch (Exception ignored) {}
    }

    /** Vrai tant que le deeplink attend le choix du chauffeur (produit non concordant) — l'écran simplifié alerte. */
    public volatile boolean attenteProduitChauffeur = false;
    private volatile long derniereAnnulationOperateurMs = 0L;
    public long derniereAnnulationOperateurMs() { return derniereAnnulationOperateurMs; }
    public String getProduitChoisiParChauffeur() { return produitChoisiParChauffeur; }
    /** Description du produit demandé par FieldService (sinon valeur brute du deeplink), pour la trace d'imputabilité. */
    public String descriptionProduitDemandePourSimplifie() {
        try {
            String wo = currentWoNum != null ? currentWoNum : "";
            String d = SimplifiedUiState.getFsProduitDesc(wo);
            if (d == null || d.isEmpty()) d = SimplifiedUiState.getProduitDemande(wo);
            return d == null ? "" : d;
        } catch (Exception e) { return ""; }
    }

    /** Libellés des produits réellement présents dans le registre (table lue lors du scan). Vide si table inconnue. */
    java.util.List<String> produitsRegistrePourSimplifie() {
        java.util.List<String> out = new java.util.ArrayList<>();
        try {
            com.pa.lcr.lcp.storage.RegisterProductStore st = new com.pa.lcr.lcp.storage.RegisterProductStore(requireContext());
            if (serialFromArgs == null) return out;
            for (com.pa.lcr.lcp.storage.RegisterProductStore.Row r : st.getAll(serialFromArgs.trim(), node)) {
                if (r.description != null && !r.description.trim().isEmpty()) out.add(r.toSpinnerLabel());
            }
        } catch (Exception ignored) {}
        return out;
    }

    /**
     * Change le produit du REGISTRE (jamais celui de FieldService). Refusé pendant une livraison.
     * Tracé dans Support. Retourne vrai si appliqué.
     */
    boolean changerProduitRegistrePourSimplifie(String label, String produitDemande) {
        try {
            if (livraisonActivePourSimplifie() || spnProduct == null || label == null || label.isEmpty()) return false;
            String avant = spnProduct.getText() != null ? spnProduct.getText().toString() : "";
            spnProduct.setText(label, false);
            produitDeepLinkIntrouvableRaison = null; // le produit choisi existe dans la table du registre
            produitChoisiParChauffeur = label; // choix express du chauffeur : lève le refus de non-concordance
            LogBus.api(node, "[PRODUIT-MANUEL] Écran simplifié (mot de passe) — registre: \"" + avant + "\" → \"" + label
                + "\" ; produit demandé (FieldService, inchangé)=" + produitDemande);
            return true;
        } catch (Exception e) { return false; }
    }

    /** Vrai si une livraison est en cours (débit ou pause) sur ce registre : aucune action automatique ne doit alors toucher au lien. */
    boolean livraisonActivePourSimplifie() {
        try {
            DeliveryController dc = controller;
            if (dc == null) return false;
            com.pa.lcr.lcp.DeliveryState st = dc.getState();
            return st == com.pa.lcr.lcp.DeliveryState.RUNNING_FLOWING || st == com.pa.lcr.lcp.DeliveryState.RUNNING_PAUSED;
        } catch (Exception ignored) { return false; }
    }

    /**
     * ✅ AJOUTÉ (11 nov 2026, demande Paul — « si la connexion est revenue, l'interface simple doit résumer sa
     * connexion, elle ne cesse pas de tourner en boucle »). Preuve (logs 11 nov 08:46) : le registre s'est
     * reconnecté ([CONNEXION] Registre connecté, [DIAGNOSTIC] écran fermé) mais le texte « LIVE: DISCONNECTED »
     * laissé par l'ancien contrôleur est resté affiché — aucun nouveau statut live n'arrive sur un registre
     * inactif — et l'écran simplifié (qui lit ce texte) est resté sur « Connexion au registre… ».
     * Vérité = la session vivante du registre (même node + même #série), pas le texte.
     */
    boolean sessionVivantePourSimplifie() {
        try {
            String serie = (serialFromArgs != null) ? serialFromArgs.trim() : "";
            com.pa.lcr.lcp.DeliveryController dc = null;
            if (!serie.isEmpty()) {
                dc = com.pa.lcr.lcp.RegisterSessionManager.get(requireContext().getApplicationContext())
                        .findLiveControllerByNodeAndSerial(node, serie);
            }
            if (dc == null) return false;
            com.pa.lcr.lcp.DeliveryState st = dc.getState();
            return st != null && st != com.pa.lcr.lcp.DeliveryState.DISCONNECTED;
        } catch (Exception e) {
            return false;
        }
    }

    /** Remplace un texte « LIVE » périmé (DISCONNECTED / OFF / COUPÉ) par l'état réel : registre connecté, prêt. */
    void corrigerLivePerimePourSimplifie() {
        try {
            if (txtLive == null) return;
            // Pendant une livraison (ou une perte de liaison en livraison), le texte « COUPÉ/injoignable » est la vérité : ne jamais
            // le remplacer par « CONNECTED - Ready » (c'était l'affichage faux vu en test).
            if (livraisonVue || liaisonPerdueCas != 0) return;
            CharSequence cs = txtLive.getText();
            String t = cs == null ? "" : cs.toString().toUpperCase(java.util.Locale.ROOT);
            if (!(t.contains("DISCONNECTED") || t.contains("(OFF)") || t.contains("COUPÉ"))) return;
            if (!sessionVivantePourSimplifie()) return;
            tabMediaReady = true;
            pendingReconnect = false;
            lastLiveText = "LIVE: CONNECTED - Ready";
            txtLive.setText("LIVE: CONNECTED - Ready");
            updateButtons(controller != null ? controller.getState() : null);
            LogBus.api(node, "[SIMPLIFIÉ] texte LIVE périmé remplacé — le registre est reconnecté (session vivante)");
        } catch (Exception e) {
            android.util.Log.w("RegisterTabFragment", "corrigerLivePerime ERR (non-bloquant): " + e.getMessage());
        }
    }

    private Runnable micAccordeCb = null;
    private final androidx.activity.result.ActivityResultLauncher<String> micPermLauncher =
            registerForActivityResult(new androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
                    accorde -> {
                        Runnable cb = micAccordeCb;
                        micAccordeCb = null;
                        if (accorde && cb != null) {
                            cb.run();
                        } else if (!accorde && getContext() != null) {
                            android.widget.Toast.makeText(getContext(),
                                    "Permission du micro refusée — message vocal impossible",
                                    android.widget.Toast.LENGTH_LONG).show();
                        }
                    });

    /** Demande la permission du micro, puis exécute {@code apresAccord} si elle est accordée. */
    void demanderMicroPourSimplifie(Runnable apresAccord) {
        micAccordeCb = apresAccord;
        micPermLauncher.launch(android.Manifest.permission.RECORD_AUDIO);
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater,
                             @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        View v = inflater.inflate(R.layout.fragment_register_tab, container, false);
        bindUi(v);
        initUi();
        wireUi();
        installLogScrollInterceptionFix();
        // ✅ CORRIGÉ POUR DE BON (14 août 2026) — deux tentatives précédentes
        // ont toutes les deux planté avec "ScrollView can host only one
        // direct child", à des profondeurs différentes dans la hiérarchie —
        // deviner la structure interne du layout n'est pas fiable. Approche
        // robuste : n'y touche plus DU TOUT. On enveloppe le contenu
        // original (v, peu importe sa structure interne) dans un NOUVEAU
        // FrameLayout créé ici, et le guide devient un simple enfant
        // supplémentaire de CE wrapper — jamais inséré dans le ScrollView
        // lui-même. Garanti de ne jamais entrer en conflit avec la règle
        // "un seul enfant direct" d'un ScrollView, peu importe ce qu'il y a
        // dedans.
        android.widget.FrameLayout wrapper = new android.widget.FrameLayout(requireContext());
        wrapper.addView(v, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));

        // ✅ AJOUTÉ (6 nov 2026, demande Paul) — écran simplifié chauffeur, posé AVANT le guide
        // d'init pour que celui-ci reste affiché par-dessus. Mode Admin = interface actuelle.
        try {
            SimplifiedDriverOverlay.attach(this, wrapper, v);
        } catch (Exception eSimple) {
            android.util.Log.w("RegisterTabFragment", "écran simplifié non posé (non-bloquant): " + eSimple.getMessage());
        }

        txtInitGuide = new android.widget.TextView(requireContext());
        txtInitGuide.setPadding(24, 16, 24, 16);
        txtInitGuide.setTextColor(0xFFFFFFFF);
        txtInitGuide.setBackgroundColor(0xCC024C3D); // vert Filgo, semi-transparent
        txtInitGuide.setTextSize(14f);
        txtInitGuide.setVisibility(View.GONE);
        txtInitGuide.setAlpha(0f);
        android.widget.FrameLayout.LayoutParams guideParams = new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
        guideParams.gravity = android.view.Gravity.TOP;
        wrapper.addView(txtInitGuide, guideParams);

        return wrapper;
    }

    private void bindUi(View v) {
        regRootScroll = v.findViewById(R.id.regRootScroll);
        txtLcrNode = v.findViewById(R.id.txtLcrNode);
        txtFrom = v.findViewById(R.id.txtFrom);
        txtSerialId = v.findViewById(R.id.txtSerialId);
        txtTicketNo = v.findViewById(R.id.txtTicketNo);
        txtSaleNo = v.findViewById(R.id.txtSaleNo);
        txtTicketPending = v.findViewById(R.id.txtTicketPending);
        spnProduct = v.findViewById(R.id.spnProduct);
        if (spnProduct != null) {
            String[] items = new String[16];
            for (int i = 0; i < 16; i++) items[i] = String.valueOf(i + 1);
            android.widget.ArrayAdapter<String> ad = new android.widget.ArrayAdapter<>(
                requireContext(), android.R.layout.simple_dropdown_item_1line, items);
            spnProduct.setAdapter(ad);
            spnProduct.setThreshold(0);
            spnProduct.setOnClickListener(v2 -> spnProduct.showDropDown());
            // ✅ AJOUTÉ (24 août 2026, demande Paul — "si je fais un
            // changement dans la section Produits et Preset je le veux
            // dans le log du tab et dans le log support") — aucun
            // écouteur n'existait pour capter une sélection manuelle dans
            // le menu déroulant. LogBus.api() alimente déjà les deux à la
            // fois (panneau local du tab + Support), un seul appel
            // suffit — même pattern que partout ailleurs dans ce fichier.
            spnProduct.setOnItemClickListener((parent, view2, position, id) -> {
                String selection = parent.getItemAtPosition(position).toString();
                LogBus.api(node, "[PRODUIT-MANUEL] Sélection manuelle: " + selection);
            });
        }
        edtPreset = v.findViewById(R.id.edtPreset);
        if (edtPreset != null) {
            // ✅ AJOUTÉ (24 août 2026, demande Paul) — même besoin pour le
            // preset. TextWatcher plutôt que onFocusChange — capture le
            // changement peu importe comment le focus est perdu (bouton,
            // clavier, changement d'onglet). Ignore les changements faits
            // PROGRAMMATIQUEMENT par l'app elle-même (ex: setText() lors
            // du repli du dernier ticket) — seul un changement initié par
            // l'utilisateur (hasFocus au moment du changement) est tracé,
            // pour ne pas noyer Support de bruit à chaque auto-remplissage.
            edtPreset.addTextChangedListener(new android.text.TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
                @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
                @Override public void afterTextChanged(android.text.Editable s) {
                    if (edtPreset.hasFocus()) {
                        LogBus.api(node, "[PRESET-MANUEL] Modification manuelle: " + s.toString());
                    }
                }
            });
        }
        btnConnect = v.findViewById(R.id.btnConnectTab);
        btnA = v.findViewById(R.id.btnA);
        btnB = v.findViewById(R.id.btnB);
        btnC = v.findViewById(R.id.btnC);
        btnContinue = v.findViewById(R.id.btnContinue);
        btnFinish = v.findViewById(R.id.btnFinish);
        txtLive = v.findViewById(R.id.txtLive);
        txtQtyNet = v.findViewById(R.id.txtQtyNet);
        txtQtyGross = v.findViewById(R.id.txtQtyGross);
        txtDecimalsInfo = v.findViewById(R.id.txtDecimalsInfo);
        txtDeliveryUid = v.findViewById(R.id.txtDeliveryUid);
        btnReprintTicket = v.findViewById(R.id.btnReprintTicket);
        btnRetourWO      = v.findViewById(R.id.btnRetourWO);
        panelWoCumul     = v.findViewById(R.id.panelWoCumul);
        txtWoCumulNet    = v.findViewById(R.id.txtWoCumulNet);
        txtWoCumulGross  = v.findViewById(R.id.txtWoCumulGross);
        txtWoCumulCount  = v.findViewById(R.id.txtWoCumulCount);
        if (panelWoCumul != null) {
            panelWoCumul.setOnClickListener(vv -> afficherDetailLivraisonsWo());
            panelWoCumul.setVisibility(android.view.View.VISIBLE);
        }
        if (txtWoCumulNet   != null) txtWoCumulNet.setText("Total NET: 0.0 L");
        if (txtWoCumulGross != null) txtWoCumulGross.setText("Total GROSS: 0.0 L");
        if (txtWoCumulCount != null) txtWoCumulCount.setText("Aucune livraison");
        btnCustomPrint   = v.findViewById(R.id.btnCustomPrint);
        btnTestPrinter   = v.findViewById(R.id.btnTestPrinter);
        btnAnnuler       = v.findViewById(R.id.btnAnnuler);
        btnScanProducts  = v.findViewById(R.id.btnScanProducts);
        cbShowLog = v.findViewById(R.id.cbShowLog);
        logPanel = v.findViewById(R.id.logPanel);
        txtLog = v.findViewById(R.id.txtLog);
        logScroll = v.findViewById(R.id.logScroll);
        btnClearLog = v.findViewById(R.id.btnClearLog);
        btnCopyLog = v.findViewById(R.id.btnCopyLog);
        btnScrollDown = v.findViewById(R.id.btnScrollDown);
        cbTxRx = v.findViewById(R.id.cbTxRx);
        cbLogTs = v.findViewById(R.id.cbLogTs);
    }

    private void initUi() {
        if (txtLcrNode != null) txtLcrNode.setText(String.format(Locale.ROOT, "LCR Node : %d", node));
        if (txtFrom != null) txtFrom.setText(String.format(Locale.ROOT, "From : %d", from));
        if (txtSerialId != null) txtSerialId.setText("#Série : " + ((serialFromArgs != null && !serialFromArgs.trim().isEmpty()) ? serialFromArgs : "—"));
        if (txtTicketNo != null) txtTicketNo.setText("Ticket Number : —");
        if (txtTicketPending != null) txtTicketPending.setText("Ticket pending : —");
        if (txtDeliveryUid != null) txtDeliveryUid.setText("Delivery UID : —");
        // ✅ FIX (7 août 2026, demande Paul — "même le ticket_number ne
        // s'affichait pas") — réapplique immédiatement les dernières valeurs
        // connues (ticket + delivery_uid) si la vue vient d'être recréée,
        // sans attendre le prochain onTicketInfo() qui peut tarder.
        if (lastKnownTicketNo != null && !lastKnownTicketNo.trim().isEmpty()) {
            if (txtTicketNo != null) txtTicketNo.setText("Ticket Number : " + lastKnownTicketNo);
        }
        if (lastUidReconstructedValue != null && !lastUidReconstructedValue.trim().isEmpty()) {
            if (txtDeliveryUid != null) txtDeliveryUid.setText("Delivery UID : " + lastUidReconstructedValue);
        }
        ticketPendingFlag = -1;
        lastDigits = 3;
        if (txtLive != null) txtLive.setText("LIVE: (en attente)");
        if (txtQtyNet != null) txtQtyNet.setText("NET: 0.0");
        if (txtQtyGross != null) txtQtyGross.setText("GROSS: 0.0");
        // ✅ AJOUTÉ (8 sept 2026, demande Paul — "si on a les données dans
        // la bd il faut juste valider est-ce le meme #serie registre et
        // node, est-ce que la table est vide non alors récupère l'info
        // selon le produit du deeplink, si vide alors scan le registre")
        // — trouvé : initUi() remettait produit/preset à des valeurs
        // codées en dur ("1"/"50") à CHAQUE recréation de vue — y
        // compris juste après une livraison (Activity recréée), effaçant
        // le vrai "PROPANE (prod1)" déjà résolu, sans jamais le
        // récupérer. Vérifie maintenant : même #série+node que la
        // dernière livraison connue ? Table RegisterProductStore non
        // vide pour ce couple ? Si oui, récupère le vrai libellé pour le
        // produit du deep link (ActiveDeliveryStore.produit) — sinon
        // garde le défaut, le vrai scan (étape PRODUIT de
        // runInitSequence()) le remplira normalement.
        String produitLabelInitUi = "1";
        String presetLabelInitUi = "50";
        try {
            com.pa.lcr.lcp.storage.ActiveDeliveryStore adsInitUi =
                new com.pa.lcr.lcp.storage.ActiveDeliveryStore(requireContext());
            com.pa.lcr.lcp.storage.ActiveDeliveryStore.ActiveDelivery adInitUi = adsInitUi.load();
            boolean memeRegistre = adInitUi != null && serialFromArgs != null
                && serialFromArgs.trim().equals(adInitUi.serialId) && adInitUi.node == node;
            if (memeRegistre) {
                if (adInitUi.preset > 0) presetLabelInitUi = String.valueOf(adInitUi.preset);
                if (adInitUi.produit > 0) {
                    com.pa.lcr.lcp.storage.RegisterProductStore prodStoreInitUi =
                        new com.pa.lcr.lcp.storage.RegisterProductStore(requireContext());
                    java.util.List<com.pa.lcr.lcp.storage.RegisterProductStore.Row> rowsInitUi =
                        prodStoreInitUi.getAll(serialFromArgs.trim(), node);
                    if (!rowsInitUi.isEmpty()) {
                        for (com.pa.lcr.lcp.storage.RegisterProductStore.Row r : rowsInitUi) {
                            if (r.noteIdx == adInitUi.produit && r.description != null && !r.description.trim().isEmpty()) {
                                StringBuilder sbInitUi = new StringBuilder(String.valueOf(adInitUi.produit))
                                    .append(" - ").append(r.description);
                                if (r.productCode != null && !r.productCode.isEmpty())
                                    sbInitUi.append(" (").append(r.productCode).append(")");
                                if (r.productType >= 0)
                                    sbInitUi.append(" [").append(com.pa.lcr.lcp.LcpLink.decodeProductType(r.productType)).append("]");
                                produitLabelInitUi = sbInitUi.toString();
                                LogBus.api(node, "[PRODUIT-CACHE] initUi() — récupéré depuis RegisterProductStore, même #série+node — " + produitLabelInitUi);
                                break;
                            }
                        }
                    }
                    // Table vide pour ce #série+node — laissé au défaut,
                    // le vrai scan (étape PRODUIT) le remplira lui-même.
                }
            }
        } catch (Exception ignoredInitUiProduit) {}
        if (edtPreset != null) edtPreset.setText(presetLabelInitUi);
        if (spnProduct != null) spnProduct.setText(produitLabelInitUi, false);
        if (cbShowLog != null) cbShowLog.setChecked(false);
        if (logPanel != null) logPanel.setVisibility(View.GONE);
        logViewSinceMs = 0L;
        if (cbTxRx != null) cbTxRx.setChecked(LogBus.SHOW_IO);
        if (cbLogTs != null) cbLogTs.setChecked(LogBus.SHOW_TS);
        updateButtons(null);
    }

    // ✅ AJOUTÉ (8 sept 2026, demande Paul — "on affiche dans l'écran que
    // la demande du wo est refusée car il y a un pending sur tel wo") —
    // message persistant (pas un toast qui disparaît) — n'interrompt et
    // ne modifie RIEN de la livraison en cours, purement informatif.
    public void afficherDemandeRefuseePendantLivraisonEnCours(String woEnCours, String woRefuse) {
        if (!isAdded() || getView() == null) return;
        if (txtLive != null) {
            txtLive.setText("⚠️ Demande refusée pour " + woRefuse + " — livraison " + woEnCours + " en cours (pending)");
        }
    }

    public void prefillFromDeepLink(String woNum, String produit, String preset) {
        produitChoisiParChauffeur = null; // nouvelle demande deeplink : l'ancien choix du chauffeur ne vaut plus
        prefillFromDeepLink(woNum, "", produit, preset);
    }

    public void prefillFromDeepLink(String woNum, String woIdGuid, String produit, String preset) {
        deliveryNotified = false; // reset pour la nouvelle livraison
        // ✅ AJOUTÉ (28 août 2026, demande Paul — "si je reviens de
        // deeplink il faut revalider car le produit peut changer, il
        // doit être valide à chaque fois qu'on arrive sur le tab par
        // deeplink") — trouvé : produitDejaResoluPourCetteSession
        // persiste tant que le tab/fragment reste vivant, y compris
        // entre PLUSIEURS deep links successifs pour des WO
        // potentiellement DIFFÉRENTS (chacun avec son propre produit
        // attendu). Réinitialise la validation SEULEMENT pour un vrai
        // deep link (woIdGuid non vide — un test local via le bouton C
        // n'en a jamais un, confirmé toute la journée) — pas pour un
        // test local répété, où le produit physique sur le registre ne
        // change pas d'un essai à l'autre.
        // ✅ CORRIGÉ (14 sept 2026, demande Paul — "il faut revalider au
        // rétablissement du tab, mais en tenant compte que du deeplink,
        // on ramène le deeplink de cette livraison, on laisse tomber le
        // changement du livreur") — trouvé : le délai de grâce de 2s
        // (woIdGuid identique + moins de 2s depuis le dernier reset)
        // était la brèche résiduelle identifiée plus tôt ce soir — un
        // deep link ré-envoyé pour la MÊME livraison (même woIdGuid,
        // rapproché) ne redéclenchait NI la revalidation registre NI le
        // réaffichage à l'écran (produitDejaResoluPourCetteSession restait
        // à sa valeur d'avant, potentiellement déjà verrouillée par une
        // correction manuelle du chauffeur après un mismatch). Un
        // rétablissement du tab doit toujours faire confiance au deep
        // link le plus frais, jamais à ce que le chauffeur a pu laisser
        // à l'écran entre-temps — retire le délai de grâce, revalide
        // maintenant à CHAQUE arrivée d'un deep link pour ce woIdGuid,
        // sans exception de temps.
        if (woIdGuid != null && !woIdGuid.isEmpty()) {
            lastReinitWoIdGuid = woIdGuid;
            lastReinitAtMs = System.currentTimeMillis();
            // ✅ AJOUTÉ (25 sept 2026, demande Paul) — ce garde (woIdGuid
            // non vide) confirme déjà qu'on est dans un vrai appel de
            // deep link, jamais un test local (New C) — même logique
            // déjà établie juste au-dessus. Pose le drapeau ici, au
            // seul endroit qui le garantit.
            venantDunVraiDeepLink = true;
            // ✅ CORRIGÉ (14 sept 2026, demande Paul — "je me fais
            // basculer sur fieldservice pour quoi ça quand je pars un
            // deeplink" — confirmé par nouveau_7.txt : deux "runInitSequence:
            // déjà en cours, appel ignoré" à 0ms d'écart, REGISTRE pris
            // 4.5s et PRODUIT 5.5s au lieu de la fraction de seconde
            // normale, assez pour dépasser le budget de 10s et déclencher
            // INIT_NON_APPROUVEE → Retour FS finish()) — trouvé : le
            // commentaire ci-dessous ("runInitSequence() a déjà son
            // propre garde de réentrance, aucun risque") était incomplet
            // — vrai pour runInitSequence() lui-même (les 7 étapes ne se
            // dupliquent pas), mais connectThisRegister(false), appelé
            // JUSTE AVANT, fait son propre travail de fond quand le
            // controller existe déjà et le média est prêt
            // (validateHeaderAsync, runStatusBLikeButton,
            // triggerWoDetectionThrottled) — une vraie communication
            // registre, sur le même canal partagé que le cycle DÉJÀ en
            // cours. Retirer le délai de grâce (correctif précédent,
            // même session) permettait à plusieurs deep links rapprochés
            // de déclencher CE bloc plusieurs fois — chaque appel
            // ajoutant sa propre contention, ralentissant le vrai cycle
            // en cours au point de lui faire manquer son budget. Ne
            // redéclenche plus si un cycle est DÉJÀ en vol
            // (initSequenceRunning) — celui-ci verra de toute façon les
            // valeurs fraîches (currentProduit/currentPreset/arguments,
            // déjà synchronisés plus bas dans cette méthode SANS
            // condition) une fois rendu à ses propres étapes PRODUIT/PRESET.
            if (initSequenceRunning.get()) {
                LogBus.api(node, "[PRODUIT] revalidation sautée — un cycle runInitSequence est déjà en vol pour ce tab (woIdGuid=" + woIdGuid + "), les valeurs fraîches seront prises en compte par ce cycle");
            } else {
                produitDejaResoluPourCetteSession = false;
                produitVerificationTerminee = false;
                LogBus.api(node, "[PRODUIT] revalidation forcée — nouveau deep link (woIdGuid=" + woIdGuid + "), le produit peut différer de la livraison précédente");
            // ✅ AJOUTÉ (8 sept 2026, demande Paul — "un nouveau wo ne
            // devrait pas avoir de dispute entre lui et l'autre, le nouveau
            // doit réinitialiser avec sa livraison") — trouvé : remettre
            // ces deux drapeaux à false ne suffisait pas — rien ne
            // relançait jamais le vrai scan derrière. isPeutDemarrerLivraison()
            // (sondée par DeepLinkHandler.lancerLivraison()) ne fait que
            // LIRE produitVerificationTerminee, elle ne le fait jamais
            // avancer elle-même. Sans cet appel, le poll restait bloqué à
            // "pas prêt" indéfiniment (10s) → refus INIT_NON_APPROUVEE —
            // ou, pire, lisait encore l'ancienne valeur "true" si ce reset
            // arrivait après coup (c'était le vrai bug). Le reset et le
            // redéclenchement doivent être le même geste atomique, pour
            // qu'un nouveau WO obtienne toujours un vrai nouveau cycle
            // complet (REGISTRE→PRODUIT→COMPARAISON_TICKET→PRESET→LIVE→
            // RETOUR_WO→ACTION), que le tab soit neuf ou déjà actif —
            // jamais l'état hérité de la livraison précédente sur ce même
            // tab.
            // ✅ AJOUTÉ (8 sept 2026, demande Paul — "je l'ai diagnostiqué
            // mais jamais réellement corrigé") — trouvé, confirmé par
            // logcat réel : sur une Activity fraîchement recréée
            // (nouveau fragment, controller encore null), cet appel à
            // runInitSequence() partait SANS jamais passer par
            // connectThisRegister() d'abord — contrairement à
            // onTabActivated() (l'autre vrai point d'entrée), qui
            // appelle TOUJOURS connectThisRegister(false) avant
            // runInitSequence(). Résultat : REGISTRE (étape 1/7)
            // échouait en 4ms (3 tentatives instantanées sur un
            // controller null, aucune vraie tentative matérielle) — bien
            // avant que RegisterSessionManager.getOrCreate() n'ait même
            // eu la chance de démarrer la vraie connexion. Même ordre
            // que onTabActivated() maintenant, ici aussi.
                connectThisRegister(false);
                runInitSequence();
            }
        }
        boolean woNumVientDeChanger = woNum != null && !woNum.isEmpty() && !woNum.equals(currentWoNum);
        if (woNum != null && !woNum.isEmpty()) {
            currentWoNum = woNum;
            // ✅ Ce WO vient directement du deep link — priorité sur toute recherche
            // par ticket_number qui pourrait se déclencher ensuite (onTicketInfo peut
            // encore rapporter le ticket de la livraison PRÉCÉDENTE un court instant).
            woNumFromDirectSource = true;
            lastTicketDetected = ""; // permettre une future recherche si ce WO change de source
        }
        // ✅ AJOUTÉ (23 sept 2026, demande Paul — capture d'écran :
        // panneau "WO complété" affichait encore le total cumulatif de
        // l'ANCIEN WO (apr-5004526, 3 livraisons) sur le tab du NOUVEAU
        // WO (apr-5004527)) — trouvé : rafraichirCumulWo() lit
        // currentWoNum au moment de l'appel, mais rien ne la
        // redéclenchait explicitement ici, juste après que ce même
        // champ vienne de changer pour un nouveau deep link — l'anti-
        // rebond partagé (2s, triggerWoDetectionThrottled) pouvait
        // bloquer le prochain appel naturel pendant que l'affichage
        // restait figé sur l'ancien WO. Déclenchement explicite ici,
        // hors anti-rebond, précisément quand le WO vient de changer.
        if (woNumVientDeChanger) {
            ui.post(() -> {
                // 3 nov 2026 : on vide d'abord l'ancien total (il appartenait à l'autre WO), puis lecture forcée.
                if (txtWoCumulNet   != null) txtWoCumulNet.setText("Total NET: 0.0 L");
                if (txtWoCumulGross != null) txtWoCumulGross.setText("Total GROSS: 0.0 L");
                if (txtWoCumulCount != null) txtWoCumulCount.setText("Aucune livraison");
                rafraichirCumulWo(true);
            });
        }
        if (woIdGuid != null && !woIdGuid.isEmpty()) currentWoIdGuid = woIdGuid;
        // ✅ AJOUTÉ (9 oct 2026, demande Paul) — stopid / productid d'un vrai deep link : relus
        // depuis la livraison courante que handleDeepLink() vient de sauvegarder (même WO).
        if (woIdGuid != null && !woIdGuid.isEmpty() && woNum != null && !woNum.isEmpty()) {
            try {
                android.content.Context ctxGuids = getContext();
                if (ctxGuids != null) {
                    com.pa.lcr.lcp.storage.ActiveDeliveryStore.ActiveDelivery adGuids =
                        new com.pa.lcr.lcp.storage.ActiveDeliveryStore(ctxGuids).load();
                    if (adGuids != null && woNum.equals(adGuids.woNum)) {
                        poserGuidsFs(woNum, adGuids.stopid, adGuids.productid);
                    }
                }
            } catch (Exception eGuids) {
                android.util.Log.w("RegisterTabFragment", "prefill stopid/productid ERR (non-bloquant): " + eGuids.getMessage());
            }
        }
        if (produit != null && !produit.isEmpty()) currentProduit = produit;
        if (preset  != null && !preset.isEmpty())  currentPreset  = preset;
        // ✅ AJOUTÉ (14 sept 2026, demande Paul — "il faut s'assurer de
        // l'appliquer dans l'ordre des inits. car plus tôt j'avais
        // initialement un preset de 10, le deeplink avait 30, le tab
        // est revenu avec 10 tandis que la demande était 30") — trouvé,
        // confirmé dans le vrai code : cette méthode met bien à jour
        // currentPreset (juste au-dessus) et l'écran (edtPreset, plus
        // bas), mais getArguments() — le Bundle figé à la création du
        // tab — n'était JAMAIS mis à jour. L'étape PRESET de
        // runInitSequence() (appelée juste après, ligne ~3113) relit
        // TOUJOURS getArguments().getString("preset") en source de
        // vérité — donc un tab créé avec preset=10 puis relancé par un
        // deep link avec preset=30 affichait 30 un instant, puis se
        // faisait écraser par runInitSequence() qui relisait le 10
        // figé dans les arguments. Synchronise maintenant les arguments
        // avec le preset du nouveau deep link, exactement comme
        // currentPreset l'est déjà — même geste, même source de vérité
        // pour l'écran et pour la vraie séquence d'init derrière.
        if (preset != null && !preset.isEmpty() && getArguments() != null) {
            getArguments().putString("preset", preset);
        }
        // ✅ AJOUTÉ (14 sept 2026, demande Paul — "valider a-t-on le même
        // trouble avec le produit du deeplink vs le tab") — trouvé,
        // confirmé dans le vrai code : MÊME trou que le preset ci-dessus,
        // et plus grave. L'étape PRODUIT de runInitSequence() (ligne
        // ~1294 et ~1323, produitDeepLinkPourAnnulation et
        // produitDeepLink) relit elle aussi TOUJOURS
        // getArguments().getString("produit") — jamais currentProduit,
        // jamais le paramètre "produit" reçu ici. Donc resolveProduct()
        // compare le produit du registre contre le produit du TOUT
        // PREMIER deep link ayant créé le tab, pas contre celui du deep
        // link courant — et pire, produitDeepLinkPourAnnulation (même
        // valeur figée) sert ensuite à décider s'il faut ANNULER la
        // livraison si le produit attendu est introuvable. Un deep link
        // ultérieur avec un produit différent pouvait donc soit afficher
        // le mauvais produit, soit déclencher une annulation basée sur
        // le mauvais produit attendu. Synchronise maintenant les
        // arguments avec le produit du nouveau deep link, même geste que
        // pour le preset.
        if (produit != null && !produit.isEmpty() && getArguments() != null) {
            getArguments().putString("produit", produit);
        }
        // ✅ CORRIGÉ (28 août 2026, demande Paul — "après ce refresh je
        // perds l'info de comparaison du produit, il n'est pas supposé
        // avoir deux livraisons il y en a qu'une") — trouvé : cette
        // méthode est appelée SANS CONDITION à l'intérieur de
        // lancerLivraison() (bouton C local ET deep link), à CHAQUE appel
        // — écrasant spnProduct/edtPreset même quand le produit était déjà
        // correctement résolu (scan matériel ou LcrDeliveryStatusDb) plus
        // tôt dans la même session de tab. Même trou que COMPARAISON_TICKET
        // et la recherche WO, corrigés plus tôt aujourd'hui — celui-ci
        // n'avait jamais été couvert. Ne touche plus l'affichage une fois
        // déjà résolu — currentProduit/currentPreset (état interne) restent
        // à jour normalement, seul l'écran ne bouge plus.
        if (!produitDejaResoluPourCetteSession) {
            if (edtPreset != null && preset != null && !preset.isEmpty())
                edtPreset.setText(preset);
            if (spnProduct != null && produit != null && !produit.isEmpty()) {
                // ✅ AJOUTÉ (8 sept 2026, demande Paul — "si le produit est
                // 3... on doit afficher ce que nous avons dans la table
                // produit... ça c'est dans la validation du produit vs
                // registre produit") — trouvé : quand le deep link donne un
                // index numérique (ex. "3"), ce code affichait le CHIFFRE
                // BRUT tel quel — jamais la vraie description depuis
                // RegisterProductStore (la table des produits déjà scannés
                // sur ce registre). Pour un index numérique, cherche
                // maintenant la vraie description dans la table — affiche
                // le chiffre brut seulement si rien n'est encore en cache
                // pour cet index (pas de scan précédent).
                String labelAffiche = produit;
                try {
                    int idxNum = Integer.parseInt(produit.trim());
                    com.pa.lcr.lcp.storage.RegisterProductStore prodStorePrefill =
                        new com.pa.lcr.lcp.storage.RegisterProductStore(requireContext());
                    com.pa.lcr.lcp.storage.RegisterProductStore.Row rowPrefill =
                        prodStorePrefill.findByNoteIdx(serialFromArgs, idxNum);
                    if (rowPrefill != null && rowPrefill.description != null && !rowPrefill.description.trim().isEmpty()) {
                        labelAffiche = rowPrefill.description;
                    }
                } catch (NumberFormatException ignoredNonNumeric) {
                    // produit textuel (ex. "propane") — affiché tel quel, comportement inchangé
                } catch (Exception ignoredLookup) {}
                spnProduct.setText(labelAffiche, false);
            }
        }
        if (txtDeliveryUid != null && woNum != null && !woNum.isEmpty())
            txtDeliveryUid.setText("Delivery UID : " + woNum);
        // ✅ Rafraîchir le cumul WO dès que le WO est connu
        ui.postDelayed(() -> rafraichirCumulWo(), 300);
    }

    private void notifyDeliveryEndedToMainActivity() {
        // ✅ Source primaire — champs stables du fragment, jamais effacés
        String woNum    = currentWoNum;
        String woIdGuid = currentWoIdGuid;
        // Fallback — ActiveDeliveryStore si les champs stables sont vides
        // (ex: tout premier appel avant tout deep link/prefill)
        if (woNum.isEmpty()) {
            try {
                com.pa.lcr.lcp.storage.ActiveDeliveryStore ads =
                    new com.pa.lcr.lcp.storage.ActiveDeliveryStore(requireContext());
                com.pa.lcr.lcp.storage.ActiveDeliveryStore.ActiveDelivery ad = ads.load();
                if (ad != null) {
                    if (ad.woNum    != null) woNum    = ad.woNum;
                    if (ad.woIdGuid != null) woIdGuid = ad.woIdGuid;
                }
            } catch (Exception ignored) {}
        }
        notifyDeliveryEndedToMainActivity(woNum, woIdGuid);
    }

    /**
     * Version explicite — utilisée par le poll de fin de livraison du bouton C,
     * où woNum/woIdGuid ont été capturés au DÉBUT de la livraison (figés) plutôt
     * que relus depuis ActiveDeliveryStore à la fin, qui peut avoir changé entre
     * temps si un autre bouton C a été cliqué pendant le poll (plusieurs minutes).
     */
    private void notifyDeliveryEndedToMainActivity(String woNumIn, String woIdGuidIn) {
        // ✅ Guard anti-doublon — une seule notification par livraison
        if (deliveryNotified) return;
        deliveryNotified = true;
        try {
            if (!(getActivity() instanceof MainActivity)) return;
            MainActivity main = (MainActivity) getActivity();

            String ticketNo = "";
            double net      = 0.0;
            double gross    = 0.0;
            String woNum    = (woNumIn    != null) ? woNumIn    : "";
            String woIdGuid = (woIdGuidIn != null) ? woIdGuidIn : "";

            // ✅ FIX (la vraie cause du bouton "Retour au WO" manquant) : net/gross
            // étaient lus en parsant le TEXTE affiché à l'écran (txtQtyNet/txtQtyGross)
            // — fragile, silencieusement à 0.0 si le format ne correspondait pas
            // exactement (locale, arrondi, etc.). Comme l'insertion en base plus
            // bas exige "fNet > 0" pour s'exécuter, un simple échec de parsing
            // faisait sauter l'écriture du ticket ENTIÈREMENT, empêchant à jamais
            // "Retour au WO" d'apparaître — même pour une livraison parfaitement
            // valide. On lit maintenant les valeurs RÉELLES depuis l'API du
            // contrôleur (net_l/gross_l), le parsing texte ne sert plus que de
            // filet de secours si l'API échoue.
            org.json.JSONObject snapDataEarly = null;
            try {
                if (controller != null) {
                    com.pa.lcr.lcp.ApiResult snapEarly = controller.api_tickSnapshot();
                    if (snapEarly != null && snapEarly.data != null) snapDataEarly = snapEarly.data;
                }
            } catch (Exception ignored) {}

            if (snapDataEarly != null) {
                net   = snapDataEarly.optDouble("net_l", -1);
                gross = snapDataEarly.optDouble("gross_l", -1);
                ticketNo = snapDataEarly.optString("ticket_no", "");
            }

            try {
                if ((net < 0) && txtQtyNet != null)
                    net = Double.parseDouble(
                        txtQtyNet.getText().toString()
                                 .replace("NET: ", "").trim());
                if ((gross < 0) && txtQtyGross != null)
                    gross = Double.parseDouble(
                        txtQtyGross.getText().toString()
                                   .replace("GROSS: ", "").trim());
                if (ticketNo.isEmpty() && txtTicketNo != null)
                    ticketNo = txtTicketNo.getText().toString()
                                   .replace("Ticket Number : ", "").trim();
            } catch (Exception ignored) {}
            if (net < 0) net = 0.0;
            if (gross < 0) gross = 0.0;

            org.json.JSONObject extra = new org.json.JSONObject();
            try {
                if (controller != null) {
                    com.pa.lcr.lcp.ApiResult snap = controller.api_tickSnapshot();
                    if (snap != null && snap.data != null) {
                        extra = snap.data;
                    }
                }
            } catch (Exception ignored) {}

            // ✅ Construire la structure que DeepLinkHandler.onDeliveryEnded() attend
            // Il lit result.fs_net_l / result.fs_gross_l / result.ticket_no
            try {
                org.json.JSONObject result = new org.json.JSONObject();
                result.put("fs_net_l",   net);
                result.put("fs_gross_l", gross);
                result.put("ticket_no",  ticketNo);
                result.put("net",        net);
                result.put("gross",      gross);
                extra.put("result",    result);
                extra.put("ticketNo",  ticketNo);
                extra.put("netL",      net);
                extra.put("grossL",    gross);
            } catch (Exception ignored) {}

            // ✅ CORRIGÉ (28 août 2026, même correctif que
            // DeepLinkHandler.onDeliveryEnded) — node/serialFromArgs déjà
            // disponibles ici, plutôt que de laisser DeepLinkHandler
            // retomber sur ses propres currentNode/currentSerialId
            // potentiellement périmés.
            // ✅ CORRIGÉ (28 août 2026) — gardait le MAC sans préfixe
            // "BT:" (substring(3) le retirait), alors que Dataverse le
            // conserve pour les livraisons normales déjà confirmées
            // aujourd'hui (ex: "BT:00:01:95:87:72:A1"). Garde le format
            // complet.
            String macPourFin = (tabTransportKey != null) ? tabTransportKey.trim() : "";
            main.onDeliveryEnded(woNum, woIdGuid, extra.toString(), node, serialFromArgs, macPourFin);

            // ✅ Insérer dans LcrDeliveryStatusDb si pas déjà fait par DeepLinkHandler
            // Cas ticket pending — le poll a quitté sans appeler onDeliveryEnded dans DeepLinkHandler
            final String fWoNum    = woNum;
            final String fTicketNo = ticketNo;
            final double fNet      = net;
            final double fGross    = gross;
            safeBg(() -> {
                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb lcrDb = null;
                try {
                    lcrDb = new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                    // Vérifier si déjà inséré par DeepLinkHandler
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow existing =
                        lcrDb.getLatestForWo(fWoNum);
                    boolean alreadyHasData = (existing != null
                        && existing.ticketNo != null
                        && !existing.ticketNo.isEmpty()
                        && existing.netL > 0);
                    // ✅ FIX : exiger fNet > 0 pour insérer faisait qu'une livraison
                    // avec un ticket VALIDE mais un net à 0 (ou légitimement bas)
                    // n'était JAMAIS enregistrée — bloquant "Retour au WO" pour rien.
                    // Un ticket non vide suffit à justifier l'enregistrement.
                    boolean hasTicketOrVolume = (fTicketNo != null && !fTicketNo.trim().isEmpty()) || fNet > 0;
                    if (!alreadyHasData && hasTicketOrVolume) {
                        android.content.ContentValues cv = new android.content.ContentValues();
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_WO_NUM,    fWoNum);
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TICKET_NO, fTicketNo);
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_NET_L,     fNet);
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_GROSS_L,   fGross);
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TYPE,
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_ORIGINAL);
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SOURCE,    "TAB");
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SYNC_STATUS,
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING);
                        // ✅ AJOUTÉ (26 août 2026, demande Paul — "on a le
                        // #série soit BD soit JSON" / screenshot écran de
                        // cohérence "aucun serial_id disponible") — trouvé,
                        // confirmé par vraie ligne de BD (ticket=81) :
                        // serial_id et lcrnode restaient VIDES ici, alors
                        // que serialFromArgs/node sont disponibles partout
                        // ailleurs dans ce fichier. Le #série existait bien
                        // (imbriqué dans payload_json.result.serial_id),
                        // juste jamais extrait vers la colonne de premier
                        // niveau — ce qui cassait toute vérification
                        // Dataverse basée sur cette colonne.
                        if (serialFromArgs != null && !serialFromArgs.trim().isEmpty()) {
                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SERIAL_ID, serialFromArgs.trim());
                        }
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_LCRNODE, node);
                        // ✅ AJOUTÉ (27 août 2026, demande Paul — "si on a
                        // l'adresse mac du BT on le veut aussi")
                        String macFiletSecurite = extraireMacDuTransportKey();
                        if (macFiletSecurite != null) {
                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_BTMAC, macFiletSecurite);
                        }
                        lcrDb.insertDelivery(cv);
                    }
                    // Rafraîchir le cumul WO après insertion
                    ui.post(() -> rafraichirCumulWo());
                } catch (Exception ignored) {
                } finally {
                    if (lcrDb != null) { try { lcrDb.close(); } catch (Exception ignored) {} }
                }
            });

        } catch (Exception ignored) {}
    }

    /** ✅ AJOUTÉ (7 août 2026, demande Paul — "icône à gauche du tab pour
     *  faire rafraîchir le tab") — point d'entrée public appelé depuis
     *  MainActivity quand l'utilisateur clique l'icône de rafraîchissement
     *  sur ce tab précis, sans avoir à l'ouvrir. Tracé distinctement dans
     *  Support pour qu'on sache que c'est CE clic précis qui a déclenché
     *  l'action, pas un rafraîchissement automatique. */
    public void triggerManualRefreshFromTabIcon() {
        LogBus.api(node, "[TAB-REFRESH] Rafraîchissement manuel déclenché depuis l'icône du tab");
        runStatusBLikeButton("tab_refresh_icon");
    }

    private void runStatusBLikeButton(String reason) {
        try {
            if (controller == null) return;
            // ✅ FIX CRITIQUE (6 août 2026, demande Paul — "j'ai récupéré le
            // #série, le node, mais rien d'autre, j'avais que des erreurs")
            // — confirmé par log terrain : "Status(B) ERR: Task ... rejected
            // from ThreadPoolExecutor[Terminated...]" se répétait à CHAQUE
            // cycle CONNECTED, avec le MÊME executor (jamais renouvelé,
            // "completed tasks" figé). Cause : controller (le champ de ce
            // fragment) ne se rafraîchit QUE dans connectThisRegister() —
            // mais quand RegisterSessionManager migre/recrée une session
            // (ex. [RSM-MIGRATE] BT↔USB, très fréquent sur ce camion précis
            // vu le log), rien ne prévient ce fragment que sa référence
            // controller en cache pointe maintenant vers un
            // DeliveryController déjà arrêté (executor interne Terminated).
            // Chaque appel à requestStatus() dessus échouait donc
            // immédiatement, systématiquement, peu importe combien de fois
            // on réessayait — exactement "que des erreurs". Ici : avant
            // d'utiliser controller, on vérifie qu'il est encore vivant, et
            // sinon on va chercher la session RÉELLE et à jour directement
            // auprès de RegisterSessionManager plutôt que de faire confiance
            // à la référence en cache.
            if (controller.isStopped()) {
                android.util.Log.w("RegisterTabFragment", "runStatusBLikeButton: controller en cache est ARRÊTÉ "
                    + "(executor Terminated) — rafraîchissement depuis RegisterSessionManager");
                LogBus.api(node, "[STATUS-B-REFRESH] controller en cache périmé — recherche de la session à jour");
                com.pa.lcr.lcp.DeliveryController fresh = null;
                try {
                    RegisterSessionManager smRefresh = RegisterSessionManager.get(requireContext());
                    if (tabTransportKey != null) fresh = smRefresh.getController(tabTransportKey, node);
                    if (fresh == null) {
                        // Le node a peut-être migré de transport — chercher peu importe lequel.
                        fresh = smRefresh.findTransportKeyForNode(node) != null
                            ? smRefresh.getController(smRefresh.findTransportKeyForNode(node), node) : null;
                    }
                } catch (Exception ignored) {}
                if (fresh != null && !fresh.isStopped()) {
                    controller = fresh;
                    LogBus.api(node, "[STATUS-B-REFRESH] session à jour retrouvée — controller rafraîchi");
                } else {
                    LogBus.api(node, "[STATUS-B-REFRESH] aucune session vivante trouvée — déclenchement diagnostic");
                    surErreurConnexion(
                        new java.io.IOException("runStatusBLikeButton: controller en cache mort et aucune session de remplacement"),
                        "STATUS_B_STALE_CONTROLLER");
                    return;
                }
            }
            if (!verifierIoAvantAction("STATUS_B")) return;
            try {
                if (tabTransportKey != null)
                    MediaTransportManager.get(requireContext())
                        .activateExclusive(tabTransportKey, reason != null ? reason : "STATUS_B");
            } catch (Exception ignored) {}
            try {
                // ✅ (ajouté 3 août 2026, demande Paul) — armer la recherche complète
                // (Dataverse + backup) pour le PROCHAIN onTicketInfo() déclenché par ce
                // requestStatus() explicite. Couvre à la fois l'entrée sur le tab
                // (TAB_ACTIVATED/AUTO_AFTER_TAB_CREATE/TAB_REACTIVATED) et le clic Status(B),
                // puisque tous passent par cette méthode.
                fullTicketSearchArmed = true;
                controller.requestStatus();
            } catch (Exception e) {
                LogBus.api(node, "Status(B) ERR: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
                surErreurConnexion(e, "STATUS_B");
                return;
            }
            ui.postDelayed(() -> {
                // ✅ FIX (13 août 2026, demande Paul — "accélérer la
                // validation... serial, lcrnode, ticket, status,
                // ticket_pending, net, gross") — trouvé : requestLiveSample()
                // était appelée deux fois de suite ici, collée par accident
                // (copier-coller), juste après que requestStatus() (ligne
                // ~1590) ait déjà lu delStatus/delCode/net/gross. Trois
                // allers-retours quasi identiques au registre pour UNE
                // activation de tab ou UN clic Status(B) — chacun en attente
                // du même verrou partagé. Retiré le doublon.
                try { if (controller != null) controller.requestLiveSample(); } catch (Exception ignored) {}
            }, 200);

            // ⏸️ (suspendu 31 juillet 2026, pending investigation régression push Dataverse) :
            // limité au clic EXPLICITE Status(B) seulement — plus déclenché automatiquement
            // à l'arrivée sur l'onglet (TAB_ACTIVATED/AUTO_AFTER_TAB_CREATE/TAB_REACTIVATED
            // appellent aussi runStatusBLikeButton(), donc sans ce filtre sur "reason" ça
            // spammait des demandes de token MSAL à chaque activation d'onglet — suspecté
            // d'avoir interféré avec le push Dataverse existant. Réactiver une fois confirmé
            // que ce n'était pas la cause (ou corrigé autrement).
            if ("STATUS_B".equals(reason)) {
                safeBg(() -> checkAndPullMissingDeliveryDetail(reason));
            }
        } catch (Exception ignored) {}
    }

    private void wireUi() {
        if (cbShowLog != null) {
            cbShowLog.setOnCheckedChangeListener((b, checked) -> {
                if (logPanel != null) logPanel.setVisibility(checked ? View.VISIBLE : View.GONE);
                LogBus.ui(node, ts("Afficher log: " + (checked ? "ON" : "OFF")));
                if (checked) { installLogScrollInterceptionFix(); scheduleLogRefresh(); }
            });
        }
        if (btnScrollDown != null && logScroll != null) {
            btnScrollDown.setOnClickListener(v -> scrollLogToBottomOnly());
        }
        if (btnClearLog != null) {
            btnClearLog.setOnClickListener(v -> {
                logViewSinceMs = System.currentTimeMillis();
                if (txtLog != null) txtLog.setText("");
                LogBus.ui(node, ts("Clear log (vue locale)"));
            });
        }
        if (btnCopyLog != null) {
            btnCopyLog.setOnClickListener(v -> {
                android.content.ClipboardManager cm =
                        (android.content.ClipboardManager) requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("log", txtLog != null ? txtLog.getText() : ""));
                LogBus.ui(node, ts("Log copié"));
            });
        }
        if (cbLogTs != null) {
            cbLogTs.setOnCheckedChangeListener((b, checked) -> {
                logTsEnabled = checked;
                LogBus.SHOW_TS = checked;
                if (controller != null) controller.setLogTimestampsEnabled(checked);
                LogBus.ui(node, ts("Timestamps: " + (checked ? "ON" : "OFF")));
                scheduleLogRefresh();
            });
        }
        if (cbTxRx != null) {
            cbTxRx.setOnCheckedChangeListener((b, checked) -> {
                LogBus.SHOW_IO = checked;
                if (controller != null) controller.setTxRxLoggingEnabled(checked);
                LogBus.ui(node, ts("TX/RX: " + (checked ? "ON" : "OFF")));
                scheduleLogRefresh();
            });
        }
        if (btnConnect != null) btnConnect.setOnClickListener(v -> {
            // ✅ FIX (7 août 2026, demande Paul — "chaque action fait dans le
            // tab qu'on puisse le suivre dans l'onglet Support... repérer ce
            // comportement selon une fonction qu'on a cliqué") — chaque
            // bouton d'action logue maintenant un marqueur clair et distinct
            // dès le clic, avant même de savoir si l'action va réussir —
            // pour qu'un futur repérage dans Support puisse toujours dire
            // "c'est CE clic qui a déclenché ce qui suit".
            LogBus.api(node, "[ACTION-CLIC] CONNECT_LCP");
            // ✅ FIX (demandé) : Connect LCP valide le transport ET le registre
            // précis avant de conclure quoi que ce soit. Si aucune session
            // n'existe encore, on reconnecte directement (rien à valider).
            // Si une session existe, on l'éprouve avec une vraie commande
            // Status — si ça réussit, déjà connecté pour de vrai ; si ça
            // échoue, reconnexion via le diagnostic (déclenché automatiquement
            // par validerTransportEtRegistrePuis en cas d'échec).
            if (controller == null) { reconnectThisRegister(true); return; }
            validerTransportEtRegistrePuis("CONNECT_LCP", () -> {
                try { Toast.makeText(requireContext(), "✅ Déjà connecté (validé)", Toast.LENGTH_SHORT).show(); } catch (Exception ignored) {}
                // ✅ AJOUTÉ (7 août 2026, demande Paul — "récupérer le
                // firmware du registre... dans le log du support") — lu à
                // chaque validation réussie de connexion, sur bg (jamais sur
                // le thread UI), résultat logué clairement dans Support.
                DeliveryController cFw = controller;
                if (cFw != null) {
                    safeBg(() -> {
                        String fw = null, productRev = null;
                        try { fw = cFw.getFirmwareVersion(); }
                        catch (Exception e) { LogBus.api(node, "[FIRMWARE] Lecture Field #60 ERR: " + safeMsg(e)); }
                        try { productRev = cFw.getProductIdRevision(); }
                        catch (Exception e) { LogBus.api(node, "[FIRMWARE] Lecture Get Product ID ERR: " + safeMsg(e)); }
                        String fwSafe = (fw != null && !fw.isEmpty()) ? fw : "(vide)";
                        String prSafe = (productRev != null && !productRev.isEmpty()) ? productRev : "(vide)";
                        // ✅ FIX (7 août 2026, demande Paul — "donne-moi l'info
                        // des deux pour voir s'il y a une différence, mon
                        // trouble pour P142 est peut-être lié à une version
                        // firmware") — les deux sources loguées côte à côte,
                        // avec un marqueur explicite si elles divergent, pour
                        // repérer facilement une différence entre camions.
                        boolean divergent = !fwSafe.equals("(vide)") && !prSafe.equals("(vide)")
                                && !prSafe.toUpperCase(java.util.Locale.ROOT).contains(fwSafe.toUpperCase(java.util.Locale.ROOT))
                                && !fwSafe.toUpperCase(java.util.Locale.ROOT).contains(prSafe.toUpperCase(java.util.Locale.ROOT));
                        LogBus.api(node, "[FIRMWARE] Field #60 (Software_NE) = " + fwSafe
                                + "  |  Get Product ID (nom+révision) = " + prSafe
                                + (divergent ? "  ⚠ DIVERGENTES" : ""));
                    });
                }
            });
        });
        if (btnA != null) btnA.setOnClickListener(v -> {
            LogBus.api(node, "[ACTION-CLIC] RESOLVE_A");
            if (controller == null) return;
            // ✅ Confirmation si RUNNING_FLOWING
            if (controller.getState() == DeliveryState.RUNNING_FLOWING) {
                new android.app.AlertDialog.Builder(requireContext())
                    .setTitle("⚠️ Resolve pendant livraison")
                    .setMessage("Une livraison est en cours.\nÊtes-vous sûr de vouloir résoudre l'état du registre ?")
                    .setPositiveButton("Confirmer", (d, w) -> doResolve())
                    .setNegativeButton("Annuler", null)
                    .show();
                return;
            }
            doResolve();
        });

        // ✅ Bouton Annuler livraison
        if (btnAnnuler != null) {
            btnAnnuler.setOnClickListener(v -> {
                LogBus.api(node, "[ACTION-CLIC] ANNULER");
                new android.app.AlertDialog.Builder(requireContext())
                    .setTitle("Confirmer l'annulation")
                    .setMessage("Aucun volume livré. La livraison sera annulée et le registre réinitialisé.")
                    .setPositiveButton("Annuler la livraison", (d, w) -> annulerLivraison())
                    .setNegativeButton("Continuer", null)
                    .show();
            });
        }
        if (btnB != null) btnB.setOnClickListener(v -> {
            LogBus.api(node, "[ACTION-CLIC] STATUS_B");
            if (controller == null) { reconnectThisRegister(true); return; }
            // ✅ FIX (demandé) : Status(B) valide maintenant le transport ET le
            // registre précis (node+serial) en envoyant une VRAIE commande
            // Status comme test définitif — pas juste io.isOpen() qui peut
            // mentir. Si la validation réussit, Status s'exécute normalement.
            // Si elle échoue, le diagnostic se déclenche automatiquement.
            validerTransportEtRegistrePuis("STATUS_B", () -> runStatusBLikeButton("STATUS_B"));
        });
        if (btnC != null) {
            btnC.setOnClickListener(v -> {
                LogBus.api(node, "[ACTION-CLIC] NEW_C");
                if (controller == null) return;
                // ✅ FIX (audit complet) : btnC (New) n'avait AUCUNE vérification
                // IO avant d'agir — seul bouton d'action à ne pas passer par le
                // diagnostic de reconnexion. Ajouté pour cohérence avec tous les
                // autres boutons (Resolve/Status/Continuer/Terminer/Annuler).
                if (!verifierIoAvantAction("NEW_C")) return;

                // ✅ FIX : lire edtPreset sur le thread UI AVANT de passer en
                // arrière-plan — accéder à une vue depuis bg.execute() n'est pas
                // garanti sécuritaire, peu importe si ça semblait fonctionner.
                final String presetTxtUi = edtPreset != null
                    ? edtPreset.getText().toString().trim() : "";

                // ✅ FIX : cette vérification faisait des requêtes SQLite synchrones
                // DIRECTEMENT sur le thread UI (ActiveDeliveryStore.load() +
                // LcrDeliveryStatusDb.getLatestForWo()). En cas de contention avec
                // d'autres accès DB en cours (plusieurs mécanismes de reconnexion
                // tournent en parallèle dans cette app), ce clic restait bloqué en
                // silence — bouton visuellement enfoncé, aucune réaction, comme un gel.
                safeBg(() -> {
                    boolean showDialog = false;
                    String curWoNumBg = "";
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow existingBg = null;
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.CumulPreset cumulBg = null;
                    double presetValBg = 0;
                    try {
                        com.pa.lcr.lcp.storage.ActiveDeliveryStore ads4 =
                            new com.pa.lcr.lcp.storage.ActiveDeliveryStore(requireContext());
                        com.pa.lcr.lcp.storage.ActiveDeliveryStore.ActiveDelivery ad4 = ads4.load();
                        curWoNumBg = (ad4 != null && ad4.woNum != null) ? ad4.woNum : "";
                        if (!curWoNumBg.isEmpty()) {
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb statusDb =
                                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                            try {
                                existingBg = statusDb.getLatestForWo(curWoNumBg);
                                // ✅ CORRIGÉ (21 oct 2026, demande Paul) — cumul de TOUTES les livraisons du bon
                                // (même stop/produit que la livraison active), pas seulement la dernière.
                                cumulBg = statusDb.cumulPourPreset(curWoNumBg,
                                    ad4 != null ? ad4.stopid : "", ad4 != null ? ad4.productid : "");
                            } finally {
                                try { statusDb.close(); } catch (Exception ignored) {}
                            }
                            if (cumulBg != null && cumulBg.nbLivraisons > 0) {
                                try {
                                    if (!presetTxtUi.isEmpty()) presetValBg = Double.parseDouble(presetTxtUi);
                                } catch (Exception ignored) {}
                                boolean livraisonComplete = (presetValBg <= 0 || cumulBg.totalNet >= presetValBg);
                                // ✅ CORRIGÉ (23 sept 2026, demande Paul —
                                // "regarde donc encore dans le code je suis
                                // certain que oui") — trouvé : cette
                                // deuxième implémentation (New C, distincte
                                // de celle déjà corrigée dans
                                // DeepLinkHandler.lancerLivraison()) ne
                                // vérifiait jamais l'état réel du registre
                                // — pouvait afficher "Bon déjà complété"
                                // même pendant une vraie livraison en cours
                                // (RUNNING_FLOWING/RUNNING_PAUSED). Même
                                // vérification appliquée ici : si le
                                // registre confirme une livraison
                                // réellement active, le dialogue ne doit
                                // jamais s'afficher.
                                if (livraisonComplete && controller != null) {
                                    com.pa.lcr.lcp.DeliveryState etatVerifNewC = controller.getState();
                                    if (etatVerifNewC == com.pa.lcr.lcp.DeliveryState.RUNNING_FLOWING
                                            || etatVerifNewC == com.pa.lcr.lcp.DeliveryState.RUNNING_PAUSED) {
                                        livraisonComplete = false;
                                    }
                                }
                                showDialog = livraisonComplete && !bypassDeliveryDialog;
                            }
                        }
                    } catch (Exception ignored) {}

                    final boolean fShowDialog = showDialog;
                    final String fCurWoNum = curWoNumBg;
                    final com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.CumulPreset fCumulBg = cumulBg;
                    final double fPresetBg = presetValBg;

                    ui.post(() -> {
                        if (!isAdded()) return;
                        if (fShowDialog && fCumulBg != null) {
                            try { LogBus.api(node, "[BON-COMPLETE] wo=" + fCurWoNum + " déjà complété — cumul "
                                + fCumulBg.nbLivraisons + " livraison(s) : " + fCumulBg.detail + " = " + fCumulBg.totalNet
                                + "L net, preset=" + fPresetBg + "L — confirmation requise (bouton C)"); } catch (Exception ignoredLb) {}
                            new android.app.AlertDialog.Builder(requireContext())
                                .setTitle("Bon déjà complété")
                                .setMessage("Le bon " + fCurWoNum + " a déjà été livré : "
                                    + (fCumulBg.nbLivraisons > 1 ? fCumulBg.detail + " = " : "")
                                    + String.format(java.util.Locale.CANADA_FRENCH, "%.1f", fCumulBg.totalNet) + " L net"
                                    + (fPresetBg > 0
                                        ? " pour un preset de " + String.format(java.util.Locale.CANADA_FRENCH, "%.1f", fPresetBg) + " L"
                                        : "")
                                    + ".\n\n"
                                    + "Le preset est déjà atteint. Voulez-vous quand même créer une nouvelle livraison sur ce même bon ?")
                                .setPositiveButton("Continuer", (d, w) -> startNewDeliveryC())
                                .setNegativeButton("Annuler", null)
                                .show();
                            return;
                        }
                        bypassDeliveryDialog = false;
                        startNewDeliveryC();
                    });
                });
            });
        }
        if (btnContinue != null) btnContinue.setOnClickListener(v -> {
            LogBus.api(node, "[ACTION-CLIC] CONTINUER");
            if (controller == null) return;
            if (!verifierIoAvantAction("CONTINUE")) return;
            if (controller.getState() != DeliveryState.RUNNING_PAUSED) {
                try { controller.requestLiveSample(); } catch (Exception ignored) {}
                try { Toast.makeText(requireContext(), "Attendre confirmation FLOW OFF", Toast.LENGTH_SHORT).show(); } catch (Exception ignored) {}
                LogBus.ui(node, ts("Continue ignoré: FLOW OFF pas encore confirmé"));
                return;
            }
            controller.resumeIfPaused();
        });
        if (btnFinish != null) btnFinish.setOnClickListener(v -> {
            LogBus.api(node, "[ACTION-CLIC] TERMINER");
            if (controller == null) return;
            if (!verifierIoAvantAction("FINISH")) return;
            boolean stableOff2 = false;
            try { stableOff2 = controller.isFlowOffStable(); } catch (Exception ignored) {}
            if (!stableOff2) {
                try { controller.requestLiveSample(); } catch (Exception ignored) {}
                try { Toast.makeText(requireContext(), "FLOW OFF en confirmation...", Toast.LENGTH_SHORT).show(); } catch (Exception ignored) {}
                return;
            }
            controller.endDelivery();
            ui.postDelayed(() -> {
                try { if (controller != null) controller.requestStatus(); } catch (Exception ignored) {}
                try { validateHeaderAsync(); } catch (Exception ignored) {}
                try { if (controller != null) controller.requestLiveSample(); } catch (Exception ignored) {}
                refreshDelCodeFromTickSnapshotThrottled();
                updateButtons(controller != null ? controller.getState() : null);
                // ✅ AJOUTÉ (28 août 2026, demande Paul — "vas y" pour le
                // clic manuel Terminer) — trouvé (log réel confirmé) : la
                // chaîne automatique (onDeliveryFinishedIfNeeded("FSM") →
                // onDeliveryFinished() → retournerAuWorkOrder()) ne se
                // déclenchait pas de façon fiable pour ce chemin — aucune
                // trace "[AUTO-BACKUP]" dans un cas confirmé où la
                // livraison s'est bel et bien terminée (12:11:45,
                // "[ÉTAT] CONNECTÉ, prêt"), laissant la livraison sans
                // JSON ni ligne BD finale. Filet de sécurité direct ici —
                // sans danger même si la chaîne automatique fonctionne
                // aussi de son côté, protégé par UNIQUE(wo_num,ticket_no)
                // ON CONFLICT IGNORE déjà en place.
                safeBg(() -> {
                    try {
                        DeliveryController c = controller;
                        if (c == null) return;
                        String ticketFin = c.api_readTicketNo23Frais();
                        if (ticketFin == null || ticketFin.isEmpty()) {
                            if (lastKnownTicketNo != null) ticketFin = lastKnownTicketNo;
                        }
                        double netFin = parseDisplayNet();
                        double grossFin = parseDisplayGross();
                        String macFin = (tabTransportKey != null) ? tabTransportKey.trim() : "";
                        org.json.JSONObject extraFin = new org.json.JSONObject();
                        extraFin.put("ticket_no", ticketFin != null ? ticketFin : "");
                        extraFin.put("sale_no", ticketFin != null ? ticketFin : "");
                        extraFin.put("net", netFin);
                        extraFin.put("gross", grossFin);
                        org.json.JSONObject resultFin = new org.json.JSONObject();
                        resultFin.put("ticket_no", ticketFin != null ? ticketFin : "");
                        resultFin.put("sale_no", ticketFin != null ? ticketFin : "");
                        resultFin.put("fs_net_l", netFin);
                        resultFin.put("fs_gross_l", grossFin);
                        extraFin.put("result", resultFin);
                        // ✅ AJOUTÉ (19 oct 2026, demande Paul — analyse tickets 61-65) — ce filet
                        // n'envoyait AUCUN jobId : onDeliveryEnded faisait donc un INSERT simple,
                        // refusé en silence par UNIQUE(wo_num,ticket_no) quand une ligne portait
                        // déjà ce ticket (litres perdus : 546.2 L ticket 63). Même source que
                        // [FILET-CONNECTED] : la ligne d'armement en cours, sinon le dernier jobId
                        // actif du contrôleur.
                        String jobIdFin = "";
                        try {
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbJobFin =
                                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                            try {
                                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow rowJobFin =
                                    dbJobFin.getRunningFlowingSafetyNet(currentWoNum, serialFromArgs);
                                if (rowJobFin != null && rowJobFin.jobId != null) jobIdFin = rowJobFin.jobId;
                            } finally {
                                try { dbJobFin.close(); } catch (Exception ignored) {}
                            }
                        } catch (Exception ignored) {}
                        if (jobIdFin.isEmpty()) {
                            String jLast = c.getLastActiveJobId();
                            if (jLast != null) jobIdFin = jLast;
                        }
                        if (!jobIdFin.isEmpty()) extraFin.put("jobId", jobIdFin);
                        MainActivity main = (MainActivity) getActivity();
                        if (main != null) {
                            main.onDeliveryEnded(currentWoNum, currentWoIdGuid, extraFin.toString(),
                                node, serialFromArgs, macFin);
                            LogBus.api(node, "[FILET-TERMINER] onDeliveryEnded appelé directement — ticket="
                                + ticketFin + " net=" + netFin + " gross=" + grossFin
                                + " jobId=" + jobIdFin);
                        }
                    } catch (Exception e) {
                        android.util.Log.w("RegisterTabFragment", "Filet sécurité TERMINER ERR: " + e.getMessage());
                    }
                });
            }, 1500);
        });

        // ✅ REPRINT: vérification divergence net/gross avant impression
        // Lit les compteurs via opGetField(45/44) — valeurs courantes du registre
        // Si delta >= 0.5L vs WO → bloquer reprint standard + ticket incident custom
        if (btnReprintTicket != null) {
            btnReprintTicket.setOnClickListener(v -> {
                LogBus.api(node, "[ACTION-CLIC] REIMPRIMER");
                DeliveryController c = controller;
                if (c == null) return;
                // ✅ FIX (audit complet) : Reprint n'avait AUCUNE vérification IO
                // avant d'agir. Ajouté pour cohérence.
                if (!verifierIoAvantAction("REPRINT")) return;
                safeBg(() -> {
                    c.printInProgress = true;
                    LogBus.api(node, "[REPRINT] Début");
                    try {
                        if (tabTransportKey != null) {
                            MediaTransportManager.get(requireContext())
                                    .activateExclusive(tabTransportKey, "REPRINT");
                        }

                        // Lire ticket_no AVANT reprint
                        String ticketNoBefore = "";
                        try {
                            ApiResult snap = c.api_tickSnapshot();
                            if (snap != null && snap.data != null) {
                                ticketNoBefore = snap.data.optString("ticket_no", "");
                                org.json.JSONObject result = snap.data.optJSONObject("result");
                                if (result != null && ticketNoBefore.isEmpty())
                                    ticketNoBefore = result.optString("ticket_no", "");
                            }
                        } catch (Exception ignored) {}

                        // Lire net/gross du WO depuis lastResultJson
                        double netWo = -1.0, grossWo = -1.0;
                        String woNum = "", woIdGuid = "";
                        try {
                            String last = com.pa.lcrdemo.DeepLinkHandler.lastResultJson;
                            if (last != null) {
                                org.json.JSONObject j = new org.json.JSONObject(last);
                                woNum    = j.optString("wonum", "");
                                woIdGuid = j.optString("woid",  "");
                                org.json.JSONObject payload = j.optJSONObject("payload");
                                if (payload != null) {
                                    org.json.JSONObject result = payload.optJSONObject("result");
                                    if (result != null) {
                                        netWo   = result.optDouble("fs_net_l",   -1.0);
                                        grossWo = result.optDouble("fs_gross_l", -1.0);
                                    }
                                }
                            }
                        } catch (Exception ignored) {}

                        // Lire net/gross courant via opGetField(45/44) — valeurs live du registre
                        double netRegistre   = -1.0;
                        double grossRegistre = -1.0;
                        try {
                            // Field #2 GrossQty_NE + Field #3 NetQty_NE
                            // Quantites facturables selon SDK LCR-II
                            double[] hw = c.readNetGrossFromHardware();
                            netRegistre   = hw[0];
                            grossRegistre = hw[1];
                        } catch (Exception ignored) {}

                        final String fTicketNoBefore = ticketNoBefore;
                        final String fWoNum          = woNum;
                        final String fWoIdGuid       = woIdGuid;
                        final double fNetWo          = netWo;
                        final double fGrossWo        = grossWo;
                        final double fNetReg         = netRegistre;
                        final double fGrossReg       = grossRegistre;

                        boolean divergence = (netWo > 0 && netRegistre > 0
                            && Math.abs(netRegistre - netWo) >= POST_DELIVERY_LEAK_THRESHOLD_L);

                        if (divergence) {
                            double delta = netRegistre - netWo;
                            LogBus.api(node, "[REPRINT] DIVERGENCE netWO=" + netWo
                                + "L netReg=" + netRegistre + "L delta=" + delta + "L");
                            ui.post(() -> {
                                if (!isAdded() || getView() == null) return;
                                StringBuilder sb = new StringBuilder();
                                sb.append("DIVERGENCE DETECTEE\n\n");
                                sb.append("Ticket ref : ").append(fTicketNoBefore).append("\n");
                                sb.append(String.format(java.util.Locale.ROOT, "NET WO       : %.3f L\n", fNetWo));
                                sb.append(String.format(java.util.Locale.ROOT, "NET registre : %.3f L\n", fNetReg));
                                sb.append(String.format(java.util.Locale.ROOT, "DELTA        : %.3f L\n\n", fNetReg - fNetWo));
                                sb.append("Reprint standard bloque.");
                                new android.app.AlertDialog.Builder(requireContext())
                                    .setTitle("Reprint bloque - Divergence")
                                    .setMessage(sb.toString())
                                    .setCancelable(false)
                                    .setPositiveButton("Imprimer ticket incident", (d, w) ->
                                        terminerPostLivraisonAvecVolumesReels(fNetReg, fGrossReg, fTicketNoBefore))
                                    .setNegativeButton("Aviser le repartiteur", (d, w) ->
                                        logFuiteVanneDataverse(fNetWo, fNetReg, fGrossWo, fGrossReg,
                                            fTicketNoBefore, fNetReg - fNetWo))
                                    .show();
                            });
                            return;
                        }

                        // Pas de divergence — reprint standard
                        ApiResult r = c.api_ticketReprintCurrent();
                        LogBus.api(node, "[REPRINT] " + (r != null ? r.msg : "null"));

                        String ticketNoAfter = "";
                        double netL = 0, grossL = 0;
                        try {
                            Thread.sleep(500);
                            ApiResult snap2 = c.api_tickSnapshot();
                            if (snap2 != null && snap2.data != null) {
                                org.json.JSONObject result = snap2.data.optJSONObject("result");
                                if (result != null) {
                                    ticketNoAfter = result.optString("ticket_no", "");
                                    netL   = result.optDouble("fs_net_l",  0);
                                    grossL = result.optDouble("fs_gross_l",0);
                                }
                            }
                        } catch (Exception ignored) {}

                        if (!ticketNoAfter.isEmpty() && !ticketNoAfter.equals(ticketNoBefore)) {
                            LogBus.api(node, "[REPRINT] Terminé — confirmé (ticket_no " + ticketNoBefore
                                    + " → " + ticketNoAfter + ", net=" + netL + "L gross=" + grossL + "L)");
                            android.content.ContentValues cv = new android.content.ContentValues();
                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_WO_NUM,       woNum);
                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_WO_ID_GUID,   woIdGuid);
                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_STOPID,       getCurrentStopId());
                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_PRODUCTID,    getCurrentProductId());
                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TICKET_NO,    ticketNoAfter);
                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TICKET_NO_REF,ticketNoBefore);
                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_NET_L,        netL);
                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_GROSS_L,      grossL);
                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TYPE,
                                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_REPRINT);
                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SOURCE,       "REGISTRE");
                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_STOP_TYPE,    "LIVRAISON");
                            cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SYNC_STATUS,
                                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING);
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb lcrDb =
                                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                            try {
                                lcrDb.insertDelivery(cv);
                            } finally {
                                try { lcrDb.close(); } catch (Exception ignored) {}
                            }
                        } else {
                            LogBus.api(node, "[REPRINT] Terminé — SANS CONFIRMATION (ticket_no toujours "
                                    + ticketNoBefore + " après la tentative — l'imprimante n'a probablement pas produit de vraie sortie)");
                        }

                    } catch (Exception e) {
                        LogBus.api(node, "[REPRINT] ERR: " + safeMsg(e));
                        surErreurConnexion(e, "REPRINT");
                    } finally {
                        c.printInProgress = false;
                    }
                });
            });
        }

        // ✅ RETOUR WO: câblage du bouton Retour au Work Order (Bloc 5)
        if (btnRetourWO != null) {
            btnRetourWO.setOnClickListener(v -> { LogBus.api(node, "[ACTION-CLIC] RETOUR_WO"); retournerAuWorkOrder(); });
        }

        // ✅ Custom print — impression ligne par ligne via opPrintText
        if (btnCustomPrint != null) {
            btnCustomPrint.setOnClickListener(v -> lancerImpressionCustom());
        }

        // ✅ AJOUTÉ (14 août 2026, demande Paul — section Ticket, sous
        // Reprint/Custom Print, "l'imprimante est associée au registre") —
        // test isolé, lecture seule, sur demande explicite uniquement.
        if (btnTestPrinter != null) {
            btnTestPrinter.setOnClickListener(v -> {
                LogBus.api(node, "[ACTION-CLIC] TEST_IMPRIMANTE");
                DeliveryController c = controller;
                // ✅ CORRIGÉ (17 août 2026, demande Paul — trouvé par log
                // réel : le clic était bien enregistré mais rien ne se
                // passait ensuite, aucun log ni toast — controller était
                // null à cet instant précis (probablement en pleine
                // reconnexion, "[INIT 1/6] REGISTRE — ÉCHEC" juste avant
                // dans le même log). Retour silencieux corrigé — visible
                // maintenant dans Support et à l'écran.
                if (c == null) {
                    LogBus.api(node, "[TEST_IMPRIMANTE] annulé — controller indisponible (reconnexion probable)");
                    ui.post(() -> android.widget.Toast.makeText(requireContext(),
                            "Registre non connecté — réessaie dans un instant",
                            android.widget.Toast.LENGTH_SHORT).show());
                    return;
                }
                if (!verifierIoAvantAction("TEST_IMPRIMANTE")) return;
                btnTestPrinter.setEnabled(false);
                safeBg(() -> {
                    try {
                        com.pa.lcr.lcp.ApiResult r = c.api_testImprimante();
                        String verdict = (r != null && r.data != null)
                                ? r.data.optString("verdict", r.msg) : "Résultat inconnu";
                        ui.post(() -> {
                            android.widget.Toast.makeText(requireContext(), verdict,
                                    android.widget.Toast.LENGTH_LONG).show();
                            btnTestPrinter.setEnabled(true);
                        });
                    } catch (Exception e) {
                        LogBus.api(node, "[TEST_IMPRIMANTE] ERR: " + safeMsg(e));
                        ui.post(() -> {
                            android.widget.Toast.makeText(requireContext(),
                                    "Erreur test imprimante: " + safeMsg(e),
                                    android.widget.Toast.LENGTH_SHORT).show();
                            btnTestPrinter.setEnabled(true);
                        });
                    }
                });
            });
        }
        if (btnScanProducts != null) {
            btnScanProducts.setOnClickListener(v -> {
                LogBus.api(node, "[ACTION-CLIC] SCAN_PRODUITS");
                lancerScanProduits();
            });
        }
    }

    public void onTabMediaStatusChanged(boolean ready, String mediaShort) {
        tabMediaReady = ready;
        tabMediaShort = (mediaShort == null || mediaShort.trim().isEmpty()) ? "—" : mediaShort.trim();
        ui.post(() -> {
            if (!isAdded() || getView() == null) return;
            if (!tabMediaReady) {
                // ✅ Message contextuel selon l'état de la livraison
                String liveMsg;
                if (controller != null) {
                    com.pa.lcr.lcp.DeliveryState st = controller.getState();
                    if (st == com.pa.lcr.lcp.DeliveryState.RUNNING_FLOWING) {
                        liveMsg = "⚠️ " + tabMediaShort + " COUPÉ pendant livraison — le registre continue physiquement — reconnectez le BT";
                    } else if (st == com.pa.lcr.lcp.DeliveryState.RUNNING_PAUSED) {
                        liveMsg = "⚠️ " + tabMediaShort + " COUPÉ — livraison en pause — reconnectez le BT";
                    } else {
                        liveMsg = "LIVE: " + libelleHorsLigne();
                    }
                } else {
                    liveMsg = "LIVE: " + libelleHorsLigne();
                }
                if (txtLive != null) txtLive.setText(liveMsg);
                pendingReconnect = true;
                updateButtons(controller != null ? controller.getState() : null);
                return;
            }
            if (pendingReconnect) { pendingReconnect = false; reconnectThisRegister(false); }
            // ✅ Toujours vérifier PENDING quand le média devient disponible
            // ✅ FIX (11 août 2026) — n'arrête PAS la boucle elle-même,
            // seulement pendant une livraison active — sinon, une fois
            // relâchée, plus rien ne relancerait jamais la vérification
            // (voir garde ajoutée au début de checkPendingDeliveryForThisRegister()
            // qui gère déjà le "sauter le travail réel").
            ui.postDelayed(() -> checkPendingDeliveryForThisRegister(), 1500);
        });
    }

    /** Appelé depuis MainActivity dialog long press. */
    public void reconnectFromDialog() {
        // ✅ DIRECTIVE CLAIRE : Reconnect (long-press) = lance le diagnostique.
        // Point final. Aucune condition sur tabMediaReady, aucun passage par
        // reconnectThisRegister()/connectThisRegister() et leurs multiples
        // branches — ce bouton force directement le même diagnostic que
        // Status/Continuer utilisent, sans détour.
        ui.post(() -> {
            try { Toast.makeText(requireContext(), "🔄 Reconnexion — diagnostic en cours...", Toast.LENGTH_SHORT).show(); } catch (Exception ignored) {}
            android.util.Log.i("RegisterTabFragment", "reconnectFromDialog: appel direct du diagnostic (sans condition)");
            surErreurConnexion(
                new java.io.IOException("Reconnect demandé manuellement (long-press)"),
                "RECONNECT_LONGPRESS_DIRECT");
        });
    }

    private void reconnectThisRegister(boolean userInitiated) {
        if (!tabMediaReady) {
            pendingReconnect = true;
            // ✅ FIX (bétonnage) : avant, quand le média était OFF, ce chemin ne
            // faisait RIEN d'actif — juste un drapeau posé + toast passif, en
            // attendant qu'un événement externe (onTabMediaStatusChanged) se
            // déclenche tout seul. Sur une vraie déconnexion USB/BT, cet
            // événement n'arrive pas forcément — d'où "reconnect ne change
            // rien". On déclenche maintenant activement le diagnostic (même
            // mécanisme que Status/Continuer), au lieu d'attendre passivement.
            if (userInitiated) {
                try { Toast.makeText(requireContext(), tabMediaShort + "(OFF) — reconnexion en cours…", Toast.LENGTH_SHORT).show(); } catch (Exception ignored) {}
                android.util.Log.w("RegisterTabFragment", "reconnectThisRegister: média OFF — diagnostic actif déclenché (userInitiated)");
                surErreurConnexion(
                    new java.io.IOException("Média OFF — reconnexion demandée par l'utilisateur"),
                    "RECONNECT_LONGPRESS");
            }
            return;
        }
        // ✅ Ne pas nullifier le controller si livraison active — le tick continue
        // Réattacher seulement le listener UI
        if (controller != null) {
            com.pa.lcr.lcp.DeliveryState st = controller.getState();
            if (st == com.pa.lcr.lcp.DeliveryState.RUNNING_FLOWING
                    || st == com.pa.lcr.lcp.DeliveryState.RUNNING_PAUSED
                    || st == com.pa.lcr.lcp.DeliveryState.ENDING) {
                android.util.Log.i("RegisterTabFragment",
                    "reconnect: livraison active (" + st + ") — réattach UI seulement, controller préservé");
                connectThisRegister(userInitiated);
                return;
            }
        }
        try { detachUiListenerSafe(); } catch (Exception ignored) {}
        controller = null;
        starting = false;
        ticketPendingFlag = -1;
        connectThisRegister(userInitiated);
    }

    private void attemptAttachIfPossible(boolean verboseLog) {
        if (!tabMediaReady && !pendingReconnect) return;
        if (uiListenerAttached && controller != null) { syncUiFromController(); return; }
        connectThisRegister(false);
    }


    private void connectThisRegister(boolean userInitiated) {
        // ✅ FIX CRITIQUE (12 août 2026, demande Paul — "j'ai un lag sur le
        // tick durant le running_flowing", puis "corrige-moi le
        // getOrCreate") — trouvé via logcat : getOrCreate() martelé
        // toutes les 1-1.5s PENDANT TOUTE la durée de RUNNING_FLOWING,
        // alors que le registre coule normalement (net/gross progressent
        // correctement dans le même log). Tracé jusqu'à MON PROPRE
        // correctif d'aujourd'hui (la reconnexion silencieuse ajoutée
        // pour éviter le dialogue de diagnostic intrusif) —
        // connectThisRegister() n'avait JAMAIS reçu la même garde que les
        // trois autres méthodes déjà corrigées aujourd'hui. Première
        // correction : sauté pendant RUNNING_FLOWING/RUNNING_PAUSED.
        // ✅ ÉLARGI (même jour) — un deuxième log a montré le MÊME
        // martèlement (4 appels getOrCreate) pendant PRESTART, entre
        // "ARMED" et l'envoi réel de "RUN" — la garde précédente ne
        // couvrait pas cette fenêtre puisque l'état n'est pas encore
        // RUNNING_FLOWING à ce moment. Élargi pour couvrir TOUTE la
        // fenêtre active d'une livraison (PRESTART → STARTING →
        // RUNNING_FLOWING → RUNNING_PAUSED → ENDING) — un vrai clic
        // utilisateur reste toujours traité normalement, peu importe
        // l'état.
        if (!userInitiated && controller != null) {
            DeliveryState stConnect = controller.getState();
            if (stConnect == DeliveryState.PRESTART || stConnect == DeliveryState.STARTING
                    || stConnect == DeliveryState.RUNNING_FLOWING || stConnect == DeliveryState.RUNNING_PAUSED
                    || stConnect == DeliveryState.ENDING) {
                return;
            }
        }
        // ✅ Si le controller existant est mort (shutdown après erreur BT "Error writing"
        // par exemple) — forcer la recréation au lieu de continuer à l'utiliser
        if (controller != null && controller.isStopped()) {
            LogBus.api(node, "Controller mort détecté — recréation forcée");
            controller = null;
        }
        // Si controller existe et transport prêt — pas besoin de recréer
        if (controller != null && tabMediaReady) {
            syncUiFromController();
            // 🔜 AMÉLIORATION FUTURE (13 août 2026, discutée avec Paul —
            // "continue à valider le tab") — les trois appels ci-dessous
            // (validateHeaderAsync, runStatusBLikeButton, triggerWoDetection
            // Throttled) déclenchent chacun leur propre séquence complète de
            // lecture registre, tous convergeant sur CE même instant
            // (TAB_REACTIVATED). Chacun a son propre anti-rebond individuel
            // (empêche la répétition sur activations rapprochées), mais rien
            // n'empêche les trois de partir ENSEMBLE sur une seule
            // activation — trois lectures quasi simultanées au lieu d'une
            // consolidée. Ajoutés à des moments différents du projet, chacun
            // pour une bonne raison propre — pas un doublon accidentel comme
            // ceux corrigés plus tôt aujourd'hui, donc pas fusionné ici sans
            // un vrai log qui montre l'impact réel et confirme qu'aucune
            // des trois ne dépend d'un effet de bord des deux autres.
            validateHeaderAsync();
            ui.postDelayed(() -> runStatusBLikeButton("TAB_REACTIVATED"), 250);
            triggerWoDetectionThrottled();
            return;
        }
        RegisterSessionManager sm = RegisterSessionManager.get(requireContext());
        DeliveryController dc = null;

        if (tabTransportKey != null && !tabTransportKey.trim().isEmpty()) {
            final String tkPinned = tabTransportKey.trim();
            try { MediaTransportManager.get(requireContext()).activateExclusive(tkPinned, "TAB_CONNECT"); } catch (Exception ignored) {}
            TransportIo io = null;
            try { io = MediaTransportManager.get(requireContext()).getByKey(tkPinned); } catch (Exception ignored) {}
            // ✅ FIX (4 août 2026, demande Paul — "j'arrive de fieldservice...
            // ça capote et ne trouve pas le registre... je débranche/rebranche
            // le câble, ça marche") — confirmé par logcat : ce chemin se
            // contentait d'activateExclusive(), qui ne fait que MARQUER un
            // transport déjà ouvert comme actif — il n'ouvre jamais
            // physiquement le port. Un rebranchement manuel déclenche
            // ACTION_USB_DEVICE_ATTACHED → permission → scan → ouverture
            // réelle (tout ce chemin OS). L'arrivée deep link, elle, ne
            // déclenche RIEN de tout ça si le câble était déjà branché avant
            // — donc io=null, "transport pinné fermé", abandon direct vers
            // diagnostic, sans jamais avoir tenté une vraie ouverture.
            //
            // ✅ FIX (4 août 2026, demande Paul — "c'est supposé passer par le
            // même connecteur transport") — la première version de ce fix
            // appelait api_openPingUsb()/api_btActivate() directement, ce qui
            // recréait exactement la fragmentation qu'on venait de
            // consolider. Corrigé : passe maintenant par
            // api_registerConnectAuto() — le point d'entrée unique
            // (USB→BT→TCP, verrou unique) construit pour tout le reste. Un
            // seul endroit initie une connexion, pas de chemin séparé ici.
            if (io == null || !io.isOpen()) {
                try {
                    com.pa.lcr.lcp.MultiRegisterApiFacadeImpl facadeOpen =
                        new com.pa.lcr.lcp.MultiRegisterApiFacadeImpl(requireActivity());
                    String serialForConnect = (serialFromArgs != null && !serialFromArgs.trim().isEmpty())
                        ? serialFromArgs.trim() : null;
                    facadeOpen.api_registerConnectAuto(serialForConnect, node);
                } catch (Exception ignored) {}
                // ✅ FIX (4 août 2026, demande Paul — "comment peut-il avoir un
                // USB(OFF) qui arrive avec ça") — ce tab reste pinné à
                // tabTransportKey pour toute sa durée de vie (fixé une seule
                // fois à sa création, onAttach()). Si le registre (même node+
                // #série) a été retrouvé par api_registerConnectAuto() sur un
                // AUTRE transport que celui-ci, revérifier seulement l'ancien
                // transport pinné (tkPinned) déclare le tab "OFF" à tort, même
                // si le même registre répond parfaitement ailleurs. On
                // retrouve ici le transport RÉEL actuellement utilisé pour ce
                // node et on réaligne le tab dessus.
                try {
                    String realTk = sm.findTransportKeyForNode(node);
                    if (realTk != null && !realTk.equalsIgnoreCase(tkPinned)) {
                        android.util.Log.i("RegisterTabFragment", "connectThisRegister: registre retrouvé sur "
                            + realTk + " au lieu de " + tkPinned + " — tab réaligné");
                        LogBus.api(node, "[TAB-REALIGN] " + tabMediaShort + "→" + realTk
                            + " (registre retrouvé sur un autre transport)");
                        tabTransportKey = realTk;
                        String up = realTk.toUpperCase(java.util.Locale.ROOT);
                        tabMediaShort = up.startsWith("BT:") ? "BT" : (up.startsWith("USB") ? "USB" : (up.startsWith("TCP:") ? "TCP" : tabMediaShort));
                        try { io = MediaTransportManager.get(requireContext()).getByKey(realTk); } catch (Exception ignored2) {}
                    } else {
                        try { io = MediaTransportManager.get(requireContext()).getByKey(tkPinned); } catch (Exception ignored2) {}
                    }
                } catch (Exception ignored) {
                    try { io = MediaTransportManager.get(requireContext()).getByKey(tkPinned); } catch (Exception ignored2) {}
                }
            }
            if (io == null || !io.isOpen()) {
                tabMediaReady = false;
                pendingReconnect = true;
                String msg = libelleHorsLigne();
                LogBus.api(node, msg);
                android.util.Log.w("RegisterTabFragment", "connectThisRegister: io=" + (io == null ? "null" : "fermé")
                        + " pour transport=" + tkPinned + " — déclenchement diagnostic");
                reportMediaOffToApi("CONNECT_CLICK", msg);
                ui.post(() -> {
                    if (!isAdded() || getView() == null) return;
                    if (txtLive != null) txtLive.setText("LIVE: " + libelleHorsLigne().replace("reconnect requis", "reconnexion en cours..."));
                    updateButtons(null);
                });
                // ✅ FIX (LA vraie cause, même bug que plus bas) : ce chemin ne
                // faisait que mettre à jour un texte puis s'arrêtait — JAMAIS
                // d'appel à surErreurConnexion(), donc jamais de diagnostic
                // déclenché. C'est le chemin le PLUS fréquemment emprunté
                // (tabTransportKey est presque toujours déjà défini pour un
                // onglet existant), donc probablement la cause principale du
                // "aucune réaction" sur long-press Reconnect / Status.
                // ✅ FIX CRITIQUE (11 août 2026, demande Paul — même
                // correctif que juste en dessous : ne déclenche le vrai
                // dialogue de diagnostic que sur un vrai geste utilisateur,
                // jamais pendant un appel automatique de création/lifecycle
                // de tab.
                if (userInitiated) {
                    surErreurConnexion(
                        new java.io.IOException("connectThisRegister: transport pinné fermé — " + tkPinned),
                        "CONNECT_THIS_REGISTER_PINNED");
                } else {
                    // ✅ FIX CRITIQUE (11 août 2026, demande Paul — même
                    // correctif que plus bas : reconnexion silencieuse au
                    // lieu d'abandonner complètement.
                    android.util.Log.i("RegisterTabFragment", "connectThisRegister: transport pinné fermé "
                        + "(appel automatique, userInitiated=false) — dialogue sauté, tentative silencieuse");
                    final String tkPinnedFinal = tkPinned;
                    safeBg(() -> {
                        try {
                            com.pa.lcr.lcp.MultiRegisterApiFacadeImpl facadeAuto =
                                new com.pa.lcr.lcp.MultiRegisterApiFacadeImpl(requireActivity());
                            String serialForAuto = (serialFromArgs != null && !serialFromArgs.trim().isEmpty())
                                ? serialFromArgs.trim() : null;
                            com.pa.lcr.lcp.ApiResult r = facadeAuto.api_registerConnectAuto(serialForAuto, node);
                            android.util.Log.i("RegisterTabFragment", "connectThisRegister: reconnexion silencieuse "
                                + "(transport pinné " + tkPinnedFinal + ") résultat code="
                                + (r != null ? r.code : "null"));
                        } catch (Exception e) {
                            android.util.Log.w("RegisterTabFragment", "connectThisRegister: reconnexion silencieuse ERR: "
                                + e.getMessage());
                        }
                    });
                }
                return;
            }
            // ✅ Si le controller du session manager est aussi mort — le retirer avant getOrCreate
            try {
                if (controller != null && controller.isStopped()) {
                    android.util.Log.i("RegisterTabFragment", "Controller mort — recréation forcée");
                    controller = null;
                }
            } catch (Exception ignored) {}
            dc = sm.getOrCreate(tkPinned, node, from, io);
        }
        if (dc == null && (tabTransportKey == null || tabTransportKey.trim().isEmpty())) {
            dc = sm.resolveOrCreateForNode(node, from);
        }
        if (dc == null) {
            LogBus.api(node, "Aucun média prêt / registre introuvable pour ce node");
            android.util.Log.w("RegisterTabFragment", "connectThisRegister: dc=null pour node=" + node
                    + " tabTransportKey=" + tabTransportKey + " userInitiated=" + userInitiated
                    + " — déclenchement diagnostic");
            // ✅ FIX (LA vraie cause du "aucune réaction" sur long-press Reconnect
            // et Status) : ce chemin se contentait d'un toast discret puis
            // s'arrêtait — JAMAIS d'appel à surErreurConnexion(), donc JAMAIS
            // de diagnostic déclenché, peu importe combien de fois le chauffeur
            // cliquait. C'est une fonction séparée de verifierIoAvantAction/
            // Status(B), avec sa propre logique d'abandon silencieux jamais
            // corrigée jusqu'ici.
            // ✅ FIX (11 août 2026, demande Paul — "enlève les tous, juste
            // le garder dans l'onglet du tab, il faut laisser l'apk d'abord
            // faire son travail d'ajouter un tab s'il y a un nouveau
            // transport") — ce chemin se déclenchait aussi automatiquement
            // pendant la création normale d'un tab (pas seulement sur un
            // vrai clic utilisateur), court-circuitant le flux normal de
            // découverte (upsertRegisterTabFromScan/probe) avant même qu'il
            // ✅ FIX CRITIQUE (11 août 2026, demande Paul — "j'ai encore des
            // écrans de diagnostique, regarde dans la couche transport") —
            // confirmé par logcat : ce chemin se déclenchait à la MÊME
            // milliseconde que la création du tab elle-même
            // (upsertRegisterTabFromScan), avec userInitiated=false —
            // court-circuitant le flux normal de découverte AVANT même
            // qu'il ait pu se terminer. Retirer le Toast (fait plus tôt)
            // n'était pas suffisant — surErreurConnexion() déclenchait
            // quand même le VRAI dialogue de diagnostic (4 étapes) en
            // arrière-plan. Corrigé pour de bon : le diagnostic forcé ne se
            // déclenche maintenant QUE sur un vrai geste utilisateur
            // (userInitiated=true) — un appel automatique pendant la
            // création du tab se contente de logger et laisse le flux
            // normal (upsertRegisterTabFromScan/probe) faire son travail
            // sans interférence.
            if (userInitiated) {
                surErreurConnexion(
                    new java.io.IOException("connectThisRegister: aucun média prêt/registre introuvable"),
                    "CONNECT_THIS_REGISTER");
            } else {
                // ✅ FIX CRITIQUE (11 août 2026, demande Paul — "si je ne le
                // fais pas [CONNECT_LCP] je n'ai pas la connexion au
                // registre") — trouvé : mon fix précédent bloquait TOUTE
                // escalade automatique, y compris la vraie logique de
                // connexion (api_registerConnectAuto), pas seulement le
                // dialogue intrusif. Résultat : sans clic manuel, plus rien
                // ne relançait la connexion tout seul. Corrigé : tente
                // maintenant une reconnexion SILENCIEUSE (même mécanisme
                // que "Reconnexion auto" dans MainActivity — pas de
                // dialogue, pas d'interruption visuelle) au lieu d'abandonner
                // complètement. Le dialogue de diagnostic reste réservé au
                // vrai clic utilisateur.
                android.util.Log.i("RegisterTabFragment", "connectThisRegister: appel automatique "
                    + "(userInitiated=false) — dialogue de diagnostic sauté, mais tentative de "
                    + "reconnexion silencieuse en arrière-plan (sans interférence visuelle)");
                safeBg(() -> {
                    try {
                        com.pa.lcr.lcp.MultiRegisterApiFacadeImpl facadeAuto =
                            new com.pa.lcr.lcp.MultiRegisterApiFacadeImpl(requireActivity());
                        String serialForAuto = (serialFromArgs != null && !serialFromArgs.trim().isEmpty())
                            ? serialFromArgs.trim() : null;
                        com.pa.lcr.lcp.ApiResult r = facadeAuto.api_registerConnectAuto(serialForAuto, node);
                        android.util.Log.i("RegisterTabFragment", "connectThisRegister: reconnexion silencieuse "
                            + "résultat code=" + (r != null ? r.code : "null") + " msg=" + (r != null ? r.msg : "null"));
                    } catch (Exception e) {
                        android.util.Log.w("RegisterTabFragment", "connectThisRegister: reconnexion silencieuse ERR: "
                            + e.getMessage());
                    }
                });
            }
            return;
        }

        controller = dc;
        try {
            String tk = sm.findTransportKeyForController(controller);
            // Ne mettre à jour tabTransportKey que si cohérent avec transportFromArgs
            if (tk != null && !tk.trim().isEmpty()) {
                if (transportFromArgs == null || transportFromArgs.trim().isEmpty()) {
                    tabTransportKey = tk.trim();
                } else if (tk.trim().equalsIgnoreCase(transportFromArgs.trim())) {
                    tabTransportKey = tk.trim();
                }
                // Sinon garder tabTransportKey original — ne pas écraser avec mauvais transport
            }
        } catch (Exception ignored) {}

        try {
            if (tabTransportKey != null) MediaTransportManager.get(requireContext()).activateExclusive(tabTransportKey, "TAB_CONNECT_FINAL");
        } catch (Exception ignored) {}
        if (!uiListenerAttached) {
            try {
                if (tabTransportKey != null) sm.attachUiListener(tabTransportKey, node, uiListener);
                else sm.attachUiListener(node, uiListener);
            } catch (Exception ignored) {}
            uiListenerAttached = true;
        }
        if (cbTxRx != null) controller.setTxRxLoggingEnabled(cbTxRx.isChecked());
        if (cbLogTs != null) controller.setLogTimestampsEnabled(cbLogTs.isChecked());
        // ✅ AJOUTÉ (21 sept 2026, demande Paul — "on relance la boucle
        // de suivi") — RegisterSessionManager dépose une demande de
        // relance quand un remplacement de contrôleur survient pendant
        // une livraison active (voir consommerRelanceSuivi) — ici, dès
        // que la (re)connexion de ce tab est confirmée, on consomme
        // cette demande et on relance le vrai suivi (pollJobUntilDone)
        // sur le NOUVEAU contrôleur, pour que onDeliveryEnded() soit à
        // nouveau appelé à la vraie fin — même mécanisme déjà utilisé
        // pour la reprise après crash (tenterFinalisationLivraisonOrpheline).
        try {
            if (tabTransportKey != null && !tabTransportKey.trim().isEmpty()) {
                String jobIdARelancer = sm.consommerRelanceSuivi(tabTransportKey.trim());
                if (jobIdARelancer != null && !jobIdARelancer.isEmpty()
                        && getActivity() instanceof MainActivity) {
                    MainActivity mainRelance = (MainActivity) getActivity();
                    if (mainRelance.getDeepLinkHandler() != null
                            && !mainRelance.getDeepLinkHandler().isPollActif(jobIdARelancer)) {
                        LogBus.api(node, "[RELANCE-SUIVI] contrôleur remplacé pendant livraison active — "
                            + "relance du suivi sur le nouveau contrôleur, jobId=" + jobIdARelancer);
                        mainRelance.getDeepLinkHandler().pollJobUntilDonePublic(
                            jobIdARelancer, node, currentWoNum, currentWoIdGuid, serialFromArgs, tabTransportKey.trim());
                    }
                }
            }
        } catch (Exception eRelanceSuivi) {
            android.util.Log.w("RegisterTabFragment", "relance suivi (remplacement contrôleur) ERR (non-bloquant): " + eRelanceSuivi.getMessage());
        }
        syncUiFromController();
        validateHeaderAsync();
        ui.postDelayed(() -> runStatusBLikeButton("AUTO_AFTER_TAB_CREATE"), 250);
        if (userInitiated) LogBus.api(node, "Connect TAB: 1 - UI attached");
        scheduleLogRefresh();
        triggerWoDetectionThrottled();
    }

    private volatile long lastWoDetectTriggerMs = 0;
    // ✅ AJOUTÉ (11 août 2026, demande Paul — "j'ai toujours le lag, trouve
    // l'erreur") — trouvé via logcat : rafraichirCumulWo() n'avait AUCUN
    // anti-rebond, appelée depuis 7 endroits séparés dans ce fichier, dont
    // au moins un self-perpétuant. Chaque appel refait un vrai scan BD
    // complet (getAllForWo, 54-56+ lignes et grandissant) — répété
    // plusieurs fois d'affilée sans rien entre les deux dans le log.
    private volatile long lastCumulWoRefreshMs = 0;
    // ✅ (ajouté 3 août 2026) — armé juste avant un déclenchement explicite (entrée tab
    // ou clic Status(B)), consommé une seule fois par onTicketInfo() pour autoriser la
    // recherche complète (Dataverse + backup). Voir lookupWoForTicket(ticketNo, allowFullSearch).
    private volatile boolean fullTicketSearchArmed = false;

    /**
     * ✅ FIX : rechercherWoDepuisRegistre()/rafraichirCumulWo() doivent tourner au
     * moment réel où la connexion est confirmée (pas seulement sur des délais fixes
     * décorrélés du temps de connexion BT) — mais connectThisRegister() peut être
     * appelée bien plus souvent qu'un vrai événement de connexion (boucles de
     * vérification périodiques existantes). Sans ce anti-rebond dédié, chaque appel
     * ouvrait une nouvelle connexion LcrDeliveryStatusDb — d'où la rafale de
     * "SQLiteConnection leaked" observée en rafale dans les logs.
     */
    private void triggerWoDetectionThrottled() {
        long now = System.currentTimeMillis();
        if (now - lastWoDetectTriggerMs < 2000) return;
        lastWoDetectTriggerMs = now;
        rechercherWoDepuisRegistre();
        rafraichirCumulWo();
    }

    private void attachUiListenerIfNeeded() {
        if (uiListenerAttached) return;
        try {
            RegisterSessionManager sm = RegisterSessionManager.get(requireContext());
            if (tabTransportKey != null) sm.attachUiListener(tabTransportKey, node, uiListener);
            else sm.attachUiListener(node, uiListener);
            uiListenerAttached = true;
            // Sync immédiat de l'état actuel pour rattraper RUNNING_FLOWING manqué
            syncUiFromController();
            LogBus.api(node, "uiListener réattaché au retour du tab");
        } catch (Exception ignored) {}
    }

    private void detachUiListenerSafe() {
        if (!uiListenerAttached) return;
        try {
            RegisterSessionManager sm = RegisterSessionManager.get(requireContext());
            if (tabTransportKey != null) sm.detachUiListener(tabTransportKey, node, uiListener);
            else sm.detachUiListener(node, uiListener);
        } catch (Exception ignored) {}
        uiListenerAttached = false;
    }

    private void syncUiFromController() {
        if (controller == null) return;
        DeliveryState st = controller.getState();
        refreshDelCodeFromTickSnapshotThrottled();
        updateButtons(st);
    }

    private void ensureSerialVisibleThrottled() {
        try {
            if (txtSerialId == null) return;
            if (headerValidatedOnce) return;
            String cur = String.valueOf(txtSerialId.getText());
            boolean missing = (cur.contains("—") || cur.trim().endsWith(":") || cur.trim().endsWith(": —"));
            if (!missing) return;
            long now = System.currentTimeMillis();
            if (now - lastHeaderValidateMs < HEADER_VALIDATE_MIN_MS) return;
            lastHeaderValidateMs = now;
            validateHeaderAsync();
        } catch (Exception ignored) {}
    }

    private void validateHeaderAsync() {
        try { if (bg.isShutdown() || bg.isTerminated()) return; } catch (Exception ignored) {}
        try {
            safeBg(() -> {
                try {
                    DeliveryController c = controller;
                    if (c == null) return;

                    // Si serial déjà connu depuis args, l'utiliser directement sans naviguer Mode 8
                    String serial = (serialFromArgs != null && !serialFromArgs.trim().isEmpty())
                        ? serialFromArgs.trim() : "";
                    int tp = -1;
                    if (serial.isEmpty()) {
                        ApiResult r = c.api_registerValidate(null, node, null, null, null, false);
                        JSONObject j = r.toJson().optJSONObject("data");
                        if (j == null) return;
                        serial = j.optString("serial_id", "");
                        tp = j.optInt("ticketPending", -1);
                    } else {
                        ApiResult r = c.api_registerValidate(null, node, null, null, null, false);
                        JSONObject j = r != null ? r.toJson().optJSONObject("data") : null;
                        if (j != null) tp = j.optInt("ticketPending", -1);
                    }

                    try { RegisterSessionManager.get(requireContext()).bindExpectedSerial(node, serial); } catch (Exception ignored) {}
                    // int tp = j.optInt("ticketPending", -1);
                    ticketPendingFlag = (tp == 1 ? 1 : (tp == 0 ? 0 : -1));

                    final String fSerial = serial;
                    ui.post(() -> {
                        if (!isAdded() || getView() == null) return;
                        if (txtSerialId != null) {
                            txtSerialId.setText("#Série : " + ((fSerial == null || fSerial.isEmpty()) ? "—" : fSerial));
                            if (fSerial != null && !fSerial.trim().isEmpty()) headerValidatedOnce = true;
                        }

                        if (txtTicketPending != null) {
                            txtTicketPending.setText("Ticket pending : " +
                                    (ticketPendingFlag == 1 ? "OUI" : (ticketPendingFlag == 0 ? "NON" : "—")));
                        }
                        refreshDelCodeFromTickSnapshotThrottled();
                        updateButtons(controller != null ? controller.getState() : null);
                        scheduleLogRefresh();
                        if (fSerial != null && !fSerial.trim().isEmpty())
                            applierDescriptionsProduits(fSerial, node);
                    });
                } catch (Exception e) {
                    LogBus.api(node, "validate header fail: " + safeMsg(e));
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {}
    }

    // ✅ AJOUTÉ (27 août 2026, demande Paul — "continue à chercher... le
    // bouton bleu") — trouvé : 17 points d'appel pour updateButtons(),
    // chacun lançant sa PROPRE recherche async (safeBg + ui.post séparés)
    // pour la visibilité de btnRetourWO. Si plusieurs appels se
    // chevauchent (probable pendant la période chargée du démarrage de
    // livraison, confirmée par la rafale de broadcasts qu'on vient de
    // corriger), un résultat plus lent mais démarré plus tôt peut écraser
    // un résultat plus rapide mais démarré après — cachant le bouton même
    // s'il devrait être visible. Numéro de séquence monotone : seul le
    // résultat du DERNIER appel démarré a le droit d'appliquer sa
    // décision à l'écran.
    private final java.util.concurrent.atomic.AtomicLong updateButtonsSeq =
        new java.util.concurrent.atomic.AtomicLong(0);
    // ✅ AJOUTÉ (27 août 2026, demande Paul — "on doit être capable de
    // lire l'évolution") — compteur pour [QTY-CALLBACK]/[QTY-AFFICHE].
    private final java.util.concurrent.atomic.AtomicLong qtyDisplaySeq =
        new java.util.concurrent.atomic.AtomicLong(0);

    private void updateButtons(DeliveryState state) {
        updateButtons(state, null);
    }

    // ✅ AJOUTÉ (28 août 2026, demande Paul — "chaque point doit donner sa
    // confirmation avant de passer au suivant... normalement quand on a
    // connected ready c'est que tout le tab est prêt à recevoir une
    // commande") — trouvé : runInitSequence() marquait RETOUR_WO "OK" dès
    // l'appel à updateButtons(), sans jamais attendre sa vraie décision
    // (calculée en arrière-plan, via LcrDeliveryStatusDb). ACTION (7/7)
    // pouvait donc se déclarer "prête" AVANT que btnRetourWO ait
    // réellement sa bonne visibilité — exactement le genre de "pas
    // vraiment confirmé" que ces étapes numérotées étaient censées
    // éliminer. doneSignal (optionnel, null pour tous les autres
    // appelants — 17+ call sites, comportement inchangé pour eux) permet
    // à RETOUR_WO de vraiment attendre cette décision précise.
    private void updateButtons(DeliveryState state, java.util.concurrent.CountDownLatch doneSignal) {
        if (btnConnect == null || btnA == null || btnB == null || btnC == null
                || btnContinue == null || btnFinish == null) {
            if (doneSignal != null) doneSignal.countDown();
            return;
        }

        if (controller == null) {
            btnConnect.setEnabled(true);
            btnA.setEnabled(false);
            btnB.setEnabled(false);
            btnC.setEnabled(false);
            btnContinue.setEnabled(false);
            btnFinish.setEnabled(false);
            if (btnReprintTicket != null) btnReprintTicket.setEnabled(false);
            if (doneSignal != null) doneSignal.countDown();
            return;
        }

        DeliveryState st = (state != null) ? state : controller.getState();
        // ✅ AJOUTÉ (9 sept 2026, demande Paul — "si je suis sur une
        // nouvelle livraison et que j'arme une livraison, le bouton
        // retour au bon de livraison devrait etre caché") — trouvé, avec
        // certitude : cette fonction ne vérifiait jamais
        // armementEnCoursParCetteSession. Pendant l'armement, avant que
        // RUNNING_FLOWING prenne vraiment effet, l'état peut encore
        // afficher CONNECTED — le bouton bleu pouvait alors montrer les
        // données de la livraison PRÉCÉDENTE sur ce même WO pendant
        // qu'une nouvelle était en train de s'armer. Caché maintenant,
        // sans exception, tant qu'un armement est en cours.
        if (armementEnCoursParCetteSession) {
            if (btnRetourWO != null) btnRetourWO.setVisibility(android.view.View.GONE);
            LogBus.apiUntilChanged(node, "BTN-RETOUR-WO.arme", "[BTN-RETOUR-WO] caché — armement en cours (" + armementEnCoursSource + ")");
            if (doneSignal != null) doneSignal.countDown();
            return;
        }
        boolean connected = (st == DeliveryState.CONNECTED);
        boolean paused    = (st == DeliveryState.RUNNING_PAUSED);
        boolean flowing   = (st == DeliveryState.RUNNING_FLOWING);
        boolean ending    = (st == DeliveryState.ENDING);

        btnConnect.setEnabled(!flowing);
        btnB.setEnabled(true);
        btnA.setEnabled((connected || paused || flowing) && tabMediaReady);

        // ✅ CORRIGÉ (28 août 2026, demande Paul — "la validation du
        // produit doit être faite avant, il y a des conséquences de
        // livrer un mauvais produit") — trouvé : btnC (NEW_C) ne
        // dépendait que de "connected" — aucune garantie que la
        // vérification produit (fire-and-forget, marquée "OK" en moins
        // de 50ms d'après le commentaire du 14 août) ait eu le temps de
        // vraiment se conclure. Exige maintenant produitVerificationTerminee
        // aussi — posé uniquement quand le vrai scan matériel conclut,
        // peu importe le délai réel.
        btnC.setEnabled(connected && produitVerificationTerminee);

        if (starting) {
            btnContinue.setEnabled(false);
            btnFinish.setEnabled(false);
        } else {
            String lt = lastLiveText;
            // ✅ CORRIGÉ (28 août 2026, demande Paul — "le bouton
            // terminer... devrait toujours rester actif") — trouvé :
            // contains("Flow OFF") (casse mixte) ne correspond qu'au
            // premier texte ("Flow OFF - waiting progression"). Les deux
            // autres ("FLOW OFF confirmed", "FLOW OFF - confirming...")
            // utilisent une casse différente (tout en majuscules) —
            // jamais reconnus, désactivant le bouton dès la transition
            // hors du tout premier état. Comparaison insensible à la
            // casse maintenant.
            boolean flowOffPhase = (lt != null && lt.toUpperCase(java.util.Locale.ROOT).contains("FLOW OFF"));
            boolean enable = (paused || flowOffPhase) && tabMediaReady;
            btnContinue.setEnabled(enable);
            btnFinish.setEnabled(enable);
        }

        // ✅ REPRINT: actif sur CONNECTED, RUNNING_PAUSED, ENDING
        if (btnReprintTicket != null) {
            btnReprintTicket.setEnabled(connected || paused || ending);
        }

        // ✅ Custom print — même visibilité que Reprint
        if (btnCustomPrint != null) {
            btnCustomPrint.setVisibility(connected || paused || ending
                ? android.view.View.VISIBLE : android.view.View.GONE);
            btnCustomPrint.setEnabled(connected || paused || ending);
        }

        // ✅ Bouton Annuler — visible si CONNECTED ou RUNNING_FLOWING
        // Désactivé si volume détecté pendant le flow
        if (btnAnnuler != null) {
            double net   = parseDisplayNet();
            double gross = parseDisplayGross();
            boolean flowStarted = (net > 0.0 || gross > 0.0);
            // ✅ Annuler seulement si une livraison a été démarrée (WO présent)
            boolean hasActiveDelivery = false;
            try {
                String uid = txtDeliveryUid != null ?
                    txtDeliveryUid.getText().toString()
                        .replace("Delivery UID : ", "").trim() : "";
                hasActiveDelivery = (!uid.isEmpty() && !uid.equals("—"))
                    || (currentWoNum != null && !currentWoNum.isEmpty());
            } catch (Exception ignored) {}
            // ✅ CORRIGÉ (28 août 2026, demande Paul — "je suis à flow
            // off, mais je n'ai plus le bouton annulé... je dois être
            // capable de l'annuler") — trouvé : hasActiveDelivery exige
            // un delivery_uid ou un currentWoNum réel — les deux restent
            // vides pour toute livraison démarrée via le bouton C local
            // (pas de vrai deep link, donc pas de contexte WO détecté).
            // Le bouton disparaissait complètement (GONE, pas juste
            // désactivé) alors qu'une vraie livraison était bel et bien
            // en cours. Être RÉELLEMENT flowing/paused est déjà une
            // preuve suffisante en soi — hasActiveDelivery ne reste
            // nécessaire que pour le cas "connected seul" (où on veut
            // éviter d'afficher Annuler si rien n'a jamais démarré).
            boolean canCancel = !starting && (flowing || paused || (connected && hasActiveDelivery));
            if (canCancel) {
                btnAnnuler.setVisibility(android.view.View.VISIBLE);
                if (flowStarted) {
                    // Volume détecté (peu importe l'état — flowing ou ticket pending) — impossible d'annuler
                    btnAnnuler.setText("⛔ Impossible d'annuler — terminez la livraison");
                    btnAnnuler.setEnabled(false);
                    btnAnnuler.setBackgroundTintList(
                        android.content.res.ColorStateList.valueOf(
                            android.graphics.Color.parseColor("#888888")));
                } else {
                    btnAnnuler.setText("⛔ Annuler la livraison");
                    btnAnnuler.setEnabled(true);
                    btnAnnuler.setBackgroundTintList(
                        android.content.res.ColorStateList.valueOf(
                            android.graphics.Color.parseColor("#CC2222")));
                }
            } else {
                btnAnnuler.setVisibility(android.view.View.GONE);
            }
        }

        // ✅ RETOUR WO: visible seulement quand livraison terminée (CONNECTED post-livraison)
        // et qu'on a des données de livraison (ticket non vide + WO actif)
        if (btnRetourWO != null) {
            // Lecture en background pour ne pas bloquer le UI thread
            final boolean connectedFinal = connected;
            final String woForCheck = currentWoNum;
            final String serialForFallback = serialFromArgs;
            // ✅ AJOUTÉ (27 août 2026) — capture le numéro de séquence de CET
            // appel précis, au moment même où il démarre — voir déclaration
            // de updateButtonsSeq plus haut.
            final long monNumeroSeq = updateButtonsSeq.incrementAndGet();
            // ✅ FIX (la vraie cause du bouton manquant après reconnexion) :
            // ActiveDeliveryStore est VIDÉ une fois la livraison terminée — donc
            // si l'onglet est recréé/reconnecté APRÈS la fin d'une livraison
            // (ex: coupure USB juste après Terminer, puis reconnexion via le
            // diagnostic), currentWoNum ne peut plus se restaurer via ce chemin
            // et reste vide indéfiniment, cachant le bouton pour toujours même
            // si un ticket parfaitement valide existe déjà dans la DB locale.
            // Filet de secours : si currentWoNum est vide, retrouver le dernier
            // WO livré pour CE #série précis (pas tous registres confondus).
            safeBg(() -> {
                String woCheck = woForCheck;
                String syncStatusTrouve = null;
                if ((woCheck == null || woCheck.isEmpty()) && serialForFallback != null && !serialForFallback.isEmpty()) {
                    try {
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbFallback =
                                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                        try {
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow lastRow =
                                    dbFallback.getLastDeliveryForSerial(serialForFallback);
                            if (lastRow != null && lastRow.woNum != null && !lastRow.woNum.isEmpty()) {
                                woCheck = lastRow.woNum;
                                syncStatusTrouve = lastRow.syncStatus;
                                final String fWoRecovered = woCheck;
                                final String fWoIdRecovered = lastRow.woIdGuid;
                                final String fStopRecovered = lastRow.stopid;
                                final String fProductRecovered = lastRow.productid;
                                android.util.Log.i("RegisterTabFragment", "btnRetourWO: currentWoNum vide — WO récupéré depuis dernière livraison serial="
                                        + serialForFallback + " -> wo=" + fWoRecovered);
                                ui.post(() -> {
                                    // ✅ CORRIGÉ (20 oct 2026, demande Paul — deep link refusé erreur_init_non_approuvee) :
                                    // ce filet (7 août) écrasait sans condition le WO et le woIdGuid par ceux de la
                                    // DERNIÈRE livraison du registre, même si un deep link venait de les poser (la porte
                                    // d'armement compare currentWoIdGuid au woIdGuid validé à l'étape PRODUIT). On ne
                                    // remplit plus que ce qui est encore vide au moment d'appliquer.
                                    if (currentWoNum != null && !currentWoNum.isEmpty()) {
                                        android.util.Log.i("RegisterTabFragment", "btnRetourWO: filet ignoré — currentWoNum déjà posé ("
                                                + currentWoNum + "), pas écrasé par " + fWoRecovered);
                                        return;
                                    }
                                    currentWoNum = fWoRecovered;
                                    if (fWoIdRecovered != null && !fWoIdRecovered.isEmpty()
                                            && (currentWoIdGuid == null || currentWoIdGuid.isEmpty())) currentWoIdGuid = fWoIdRecovered;
                                    poserGuidsFs(fWoRecovered, fStopRecovered, fProductRecovered);
                                });
                            }
                        } finally {
                            try { dbFallback.close(); } catch (Exception ignored) {}
                        }
                    } catch (Exception ignored) {}
                }
                // ✅ AJOUTÉ (11 août 2026, demande Paul — "je veux le repli
                // car dans la BD locale et JSON on sait si c'est pending ou
                // pas") — deuxième étage de la cascade : si la BD locale
                // n'a toujours rien pour ce #série, chercher dans le backup
                // JSON (Téléchargements) — méthode déjà existante et
                // utilisée ailleurs dans ce fichier (reconstruction
                // delivery_uid). Le vrai statut "pending ou pas" reste
                // visible via sync_status quand la BD locale trouve
                // quelque chose (JSON backup seul ne porte pas ce champ,
                // c'est un simple fichier de secours, pas une BD de sync).
                if ((woCheck == null || woCheck.isEmpty()) && serialForFallback != null && !serialForFallback.isEmpty()) {
                    try {
                        String woJson = com.pa.lcr.lcp.storage.LocalDeliveryBackup
                            .findMostRecentWoForSerialFromJsonBackups(requireContext(), serialForFallback.trim());
                        if (woJson != null && !woJson.isEmpty()) {
                            woCheck = woJson;
                            android.util.Log.i("RegisterTabFragment", "btnRetourWO: WO récupéré depuis backup JSON serial="
                                + serialForFallback + " -> wo=" + woJson);
                            final String fWoJson = woJson;
                            ui.post(() -> currentWoNum = fWoJson);
                        }
                    } catch (Exception ignored) {}
                }
                final String fSyncStatusTrouve = syncStatusTrouve;

                boolean hasData = false;
                // ✅ AJOUTÉ (27 août 2026, demande Paul — "contre-vérifie
                // pourquoi tu es incapable de finir ce travail correctement"
                // — bouton bleu manquant) — trace complète de la décision,
                // à chaque étape, pour que le prochain test donne une
                // réponse certaine plutôt qu'une théorie de plus.
                if (woCheck != null && !woCheck.isEmpty()) {
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb db = null;
                    try {
                        db = new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow row =
                            db.getLatestForWo(woCheck);
                        // ✅ FIX : n'exiger un ticket non vide QUE pour une livraison
                        // normale. Une ANNULATION (cas confirmé par logcat : ticket
                        // vide + net négatif après plusieurs pressions rapides sur C)
                        // est un enregistrement légitime — sans ce correctif, le
                        // chauffeur restait bloqué sans AUCUN moyen de retourner au
                        // bon de travail après une annulation.
                        boolean isAnnulation = row != null && "ANNULATION".equalsIgnoreCase(row.type);
                        boolean hasTicket = row != null && row.ticketNo != null && !row.ticketNo.isEmpty();
                        // ✅ AJOUTÉ (18 sept 2026, demande Paul — "si
                        // toutefois l'impression est obligatoire ou doit
                        // tenir compte du jobid pour récupérer le
                        // ticket_number") — quand l'impression est
                        // obligatoire, ticket_no reste légitimement vide
                        // pendant TOUT RUNNING_FLOWING (le vrai numéro
                        // n'existe qu'après impression, à la toute fin —
                        // documenté, pas un bug). La ligne existe bel et
                        // bien, retrouvable par job_id — donc considérée
                        // comme une vraie donnée même sans ticket_no,
                        // pour que le bouton ne reste pas caché à tort
                        // pendant qu'une livraison à impression
                        // obligatoire est en cours.
                        boolean hasJobId = row != null && row.jobId != null && !row.jobId.trim().isEmpty();
                        // ✅ 17 nov 2026 (logs Paul) — une ligne ERROR (sans ticket ni job) est quand même une trace pour ce WO :
                        // le chauffeur doit pouvoir retourner au bon de travail après une annulation.
                        boolean isErreur = row != null && "ERROR".equalsIgnoreCase(row.type);
                        hasData = row != null && (hasTicket || isAnnulation || hasJobId || isErreur);
                        LogBus.apiUntilChanged(node, "BTN-RETOUR-WO.woCheck", "[BTN-RETOUR-WO] woCheck=" + woCheck + " connectedFinal=" + connectedFinal
                                + " row=" + (row != null) + " row.ticketNo=" + (row != null ? row.ticketNo : "n/a")
                                + " row.type=" + (row != null ? row.type : "n/a")
                                + " isAnnulation=" + isAnnulation + " hasTicket=" + hasTicket
                                + " hasJobId=" + hasJobId + " hasData=" + hasData);
                    } catch (Exception e) {
                        LogBus.api(node, "[BTN-RETOUR-WO] ERR pendant getLatestForWo(" + woCheck + "): " + e.getMessage());
                    } finally {
                        if (db != null) { try { db.close(); } catch (Exception ignored) {} }
                    }
                } else {
                    LogBus.apiUntilChanged(node, "BTN-RETOUR-WO.woVide", "[BTN-RETOUR-WO] woCheck vide/null — currentWoNum=" + woForCheck
                            + " serialFromArgs=" + serialForFallback + " — aucune vérification possible, bouton restera caché");
                }
                final boolean show = connectedFinal && hasData;
                LogBus.apiUntilChanged(node, "BTN-RETOUR-WO.decision", "show=" + show + "|" + connectedFinal + "|" + hasData, "[BTN-RETOUR-WO] décision finale — show=" + show
                        + " (connectedFinal=" + connectedFinal + " hasData=" + hasData
                        + " monNumeroSeq=" + monNumeroSeq + " dernierNumeroSeq=" + updateButtonsSeq.get() + ")");
                ui.post(() -> {
                    if (!isAdded() || getView() == null || btnRetourWO == null) return;
                    // ✅ AJOUTÉ (27 août 2026) — si un appel PLUS RÉCENT à
                    // updateButtons() a démarré depuis que CET appel-ci a
                    // capturé son numéro, on abandonne — un résultat plus
                    // rapide et plus à jour a probablement déjà appliqué la
                    // bonne décision, ou est sur le point de le faire. Ne
                    // jamais laisser un résultat périmé écraser un résultat
                    // plus récent.
                    if (monNumeroSeq != updateButtonsSeq.get()) {
                        LogBus.apiUntilChanged(node, "BTN-RETOUR-WO.perime", "perime", "[BTN-RETOUR-WO] résultat périmé ignoré (monNumeroSeq=" + monNumeroSeq
                                + " != dernierNumeroSeq=" + updateButtonsSeq.get() + ")");
                        if (doneSignal != null) doneSignal.countDown();
                        return;
                    }
                    boolean encoreVraimentConnecteMaintenant = controller != null
                        && controller.getState() == DeliveryState.CONNECTED
                        && !armementEnCoursParCetteSession;
                    if (show && !encoreVraimentConnecteMaintenant) {
                        // ✅ CORRIGÉ (9 sept 2026, demande Paul — "le bouton
                        // ne devrait pas etre présent si j'ai
                        // running_flowing") — trouvé : armementEnCoursParCetteSession
                        // seul ne suffisait pas — ce drapeau peut redevenir
                        // faux AVANT que l'état soit vraiment stabilisé à
                        // RUNNING_FLOWING (le flag se remet à false à la
                        // toute fin de runInitSequence(), après l'étape
                        // LIVE qui a déjà fait la vraie transition). Relit
                        // maintenant l'état frais du contrôleur, juste
                        // avant d'afficher — le dernier mot revient
                        // toujours à l'état réel au moment précis d'agir,
                        // jamais à une valeur capturée plus tôt pendant la
                        // recherche BD en arrière-plan.
                        btnRetourWO.setVisibility(android.view.View.GONE);
                        LogBus.apiUntilChanged(node, "BTN-RETOUR-WO.etatReel", "[BTN-RETOUR-WO] caché — état réel plus CONNECTED au moment d'afficher (probablement RUNNING_FLOWING)");
                        if (doneSignal != null) doneSignal.countDown();
                        return;
                    }
                    if (show) {
                        btnRetourWO.setVisibility(android.view.View.VISIBLE);
                        btnRetourWO.setEnabled(true);
                        // ✅ AJOUTÉ (11 août 2026, demande Paul — "dans la BD
                        // locale et JSON on sait si c'est pending ou pas")
                        // — statut de synchronisation affiché directement
                        // sur le bouton quand connu (via la BD locale
                        // seulement — le backup JSON seul ne porte pas ce
                        // champ, voir commentaire plus haut).
                        String texteBouton = "Retour au Bon de livraison";
                        if ("PENDING".equals(fSyncStatusTrouve)) {
                            texteBouton += " (⏳ pas encore synchronisé)";
                        } else if ("SYNCED".equals(fSyncStatusTrouve)) {
                            texteBouton += " (✅ synchronisé)";
                        } else if ("ERROR".equals(fSyncStatusTrouve)) {
                            texteBouton += " (⚠ échec de sync)";
                        }
                        btnRetourWO.setText(texteBouton);
                        btnRetourWO.setBackgroundColor(android.graphics.Color.parseColor("#185FA5"));
                        btnRetourWO.setOnClickListener(v -> { LogBus.api(node, "[ACTION-CLIC] RETOUR_WO"); retournerAuWorkOrder(); });
                    } else {
                        btnRetourWO.setVisibility(android.view.View.GONE);
                    }
                    if (doneSignal != null) doneSignal.countDown();
                });
            });
        } else if (doneSignal != null) {
            doneSignal.countDown();
        }
    }

    // =========================================================
    // ✅ Impression custom — ticket ligne par ligne via opPrintText
    // =========================================================
    private void lancerImpressionCustom() {
        LogBus.api(node, "[ACTION-CLIC] IMPRESSION_CUSTOM");
        DeliveryController c = controller;
        if (c == null) return;
        // ✅ FIX (audit complet) : Print Custom n'avait AUCUNE vérification IO
        // avant d'agir. Ajouté pour cohérence.
        if (!verifierIoAvantAction("CUSTOM_PRINT")) return;

        if (btnCustomPrint != null) btnCustomPrint.setEnabled(false);

        safeBg(() -> {
            if (c != null) c.printInProgress = true;
            try {
                // Lire données depuis lastResultJson
                String ticketNo = "", saleNo = "", serialId = "", woNum = "";
                double netL = 0, grossL = 0;
                String startUtc = "", endUtc = "";

                try {
                    String last = com.pa.lcrdemo.DeepLinkHandler.lastResultJson;
                    if (last != null) {
                        org.json.JSONObject j = new org.json.JSONObject(last);
                        woNum = j.optString("wonum", "");
                        org.json.JSONObject payload = j.optJSONObject("payload");
                        if (payload != null) {
                            org.json.JSONObject result = payload.optJSONObject("result");
                            if (result != null) {
                                ticketNo = result.optString("ticket_no",  "");
                                saleNo   = result.optString("sale_no",    "");
                                serialId = result.optString("serial_id",  "");
                                netL     = result.optDouble("fs_net_l",   0);
                                grossL   = result.optDouble("fs_gross_l", 0);
                                startUtc = result.optString("start_utc",  "");
                                endUtc   = result.optString("end_utc",    "");
                            }
                        }
                    }
                } catch (Exception ignored) {}

                // Construire les lignes du ticket
                int cols = 30;
                String sep = "=".repeat(cols);
                String dashs = "-".repeat(cols);
                java.util.List<String> lines = new java.util.ArrayList<>();
                lines.add(sep);
                lines.add(center("TICKET DE LIVRAISON", cols));
                lines.add(sep);
                lines.add("WO       : " + woNum);
                lines.add("Ticket # : " + ticketNo);
                lines.add("Vente #  : " + saleNo);
                lines.add("Serie    : " + serialId);
                lines.add(dashs);
                lines.add(String.format("NET      : %.1f L", netL));
                lines.add(String.format("GROSS    : %.1f L", grossL));
                lines.add(dashs);
                lines.add("Debut    : " + formatUtc(startUtc));
                lines.add("Fin      : " + formatUtc(endUtc));
                lines.add(sep);
                lines.add("");

                // Envoyer ligne par ligne via opPrintText
                if (tabTransportKey != null) {
                    MediaTransportManager.get(requireContext())
                        .activateExclusive(tabTransportKey, "CUSTOM_PRINT");
                }
                int errors = 0;
                int total = lines.size();
                LogBus.api(node, "[CUSTOM_PRINT] Début — " + total + " ligne(s) à imprimer (WO=" + woNum
                        + " ticket=" + ticketNo + ")");
                int idxLigne = 0;
                for (String line : lines) {
                    idxLigne++;
                    String apercu = line.trim().isEmpty() ? "(ligne vide)" : line;
                    long t0 = System.currentTimeMillis();
                    try {
                        c.api_printTextLine(line);
                        long dt = System.currentTimeMillis() - t0;
                        LogBus.api(node, "[CUSTOM_PRINT] Ligne " + idxLigne + "/" + total
                                + " OK (" + dt + "ms): \"" + apercu + "\"");
                        Thread.sleep(150);
                    } catch (Exception e) {
                        errors++;
                        long dt = System.currentTimeMillis() - t0;
                        LogBus.api(node, "[CUSTOM_PRINT] Ligne " + idxLigne + "/" + total
                                + " ERR (" + dt + "ms): \"" + apercu + "\" — " + safeMsg(e));
                        surErreurConnexion(e, "CUSTOM_PRINT");
                    }
                }
                LogBus.api(node, "[CUSTOM_PRINT] Terminé — " + (total - errors) + "/" + total
                        + " ligne(s) réussie(s)" + (errors > 0 ? ", " + errors + " échouée(s)" : ""));

                final int fErrors = errors;
                ui.post(() -> {
                    if (fErrors == 0) {
                        android.widget.Toast.makeText(requireContext(),
                            "✅ Impression custom envoyée", android.widget.Toast.LENGTH_SHORT).show();
                    } else {
                        android.widget.Toast.makeText(requireContext(),
                            "⚠️ " + fErrors + " ligne(s) en erreur", android.widget.Toast.LENGTH_SHORT).show();
                    }
                    if (btnCustomPrint != null) btnCustomPrint.setEnabled(true);
                });

            } catch (Exception e) {
                LogBus.api(node, "[CUSTOM_PRINT] ERR: " + safeMsg(e));
                ui.post(() -> {
                    android.widget.Toast.makeText(requireContext(),
                        "Erreur impression: " + safeMsg(e), android.widget.Toast.LENGTH_SHORT).show();
                    if (btnCustomPrint != null) btnCustomPrint.setEnabled(true);
                });
            } finally {
                if (c != null) c.printInProgress = false;
            }
        });
    }

    private static String center(String s, int cols) {
        if (s.length() >= cols) return s.substring(0, cols);
        int pad = (cols - s.length()) / 2;
        return " ".repeat(pad) + s;
    }

    private static String formatUtc(String utc) {
        if (utc == null || utc.isEmpty()) return "—";
        // 2026-06-15T17:43:42.549Z → 15/06 17:43
        try {
            return utc.substring(8, 10) + "/" + utc.substring(5, 7)
                + " " + utc.substring(11, 16);
        } catch (Exception ignored) { return utc; }
    }
    // Compile payload complet → SQLite local → MSAL push → deep link FSM
    // =========================================================
    private void retournerAuWorkOrder() {
        android.util.Log.i("RetourWO", "Clic reçu — démarrage retournerAuWorkOrder()");
        if (!(getActivity() instanceof MainActivity)) {
            android.util.Log.w("RetourWO", "getActivity() n'est pas MainActivity — abandon");
            return;
        }
        MainActivity main = (MainActivity) getActivity();

        // Désactiver le bouton pendant le traitement
        if (btnRetourWO != null) btnRetourWO.setEnabled(false);

        safeBg(() -> {
            try {
                // ✅ AJOUTÉ (2 sept 2026, demande Paul — "le bouton blue
                // doit avoir une validation est-ce que le wo_ticket_number
                // (sale_number) est dans la bd local, si oui est-ce qu'il
                // est sync, si oui on fait juste basculer à fieldservice.
                // sinon on met à jours avec l'état réel du wo") — trouvé :
                // ce bouton refaisait TOUJOURS la reconstruction complète,
                // même quand le flux automatique (onDeliveryEnded) avait
                // déjà tout fait correctement. Le but réel du bouton est
                // de retourner à FieldService — mais sans rien oublier
                // derrière : cette validation garantit qu'on ne refait le
                // travail QUE si c'est vraiment nécessaire.
                try {
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbValidation =
                        new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow rowValidation;
                    try {
                        rowValidation = (currentWoNum != null && !currentWoNum.isEmpty())
                            ? dbValidation.getLatestForWo(currentWoNum) : null;
                    } finally {
                        try { dbValidation.close(); } catch (Exception ignored) {}
                    }
                    if (rowValidation != null
                            && com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_SYNCED.equals(rowValidation.syncStatus)) {
                        LogBus.api(node, "[RETOUR-WO] WO déjà en BD et SYNCED — bascule directe vers FieldService, sans reconstruction");
                        // ✅ CORRIGÉ (2 sept 2026, demande Paul — "tout le
                        // processus a été hijacké") — trouvé : ce
                        // raccourci appelait finish() SANS JAMAIS
                        // informer FieldService (aucun appel à
                        // retournerFieldService()) — FieldService, sans
                        // confirmation reçue, renvoyait le même deep
                        // link, hijackant tout le processus suivant.
                        // Construit le résultat depuis rowValidation
                        // (déjà en BD, déjà correct) et informe
                        // vraiment FieldService avant de fermer.
                        try {
                            org.json.JSONObject extraShortcut = new org.json.JSONObject();
                            org.json.JSONObject resultShortcut = new org.json.JSONObject();
                            resultShortcut.put("fs_net_l", rowValidation.netL);
                            resultShortcut.put("fs_gross_l", rowValidation.grossL);
                            resultShortcut.put("ticket_no", rowValidation.ticketNo != null ? rowValidation.ticketNo : "");
                            extraShortcut.put("result", resultShortcut);
                            MainActivity mainShortcut = (MainActivity) getActivity();
                            if (mainShortcut != null && mainShortcut.getDeepLinkHandler() != null) {
                                mainShortcut.getDeepLinkHandler().retournerFieldServicePublic(
                                    currentWoNum, currentWoIdGuid, "termine", extraShortcut.toString());
                                com.pa.lcrdemo.DeepLinkHandler.marquerLivraisonTerminee(currentWoNum);
                                LogBus.api(node, "[RETOUR-WO] FieldService informé (déjà SYNCED) — ticket=" + rowValidation.ticketNo);
                            }
                        } catch (Exception eShortcut) {
                            LogBus.api(node, "[RETOUR-WO] retour FieldService (raccourci SYNCED) ERR (non-bloquant): " + eShortcut.getMessage());
                        }
                        ui.post(() -> { try { if (getActivity() != null) getActivity().finish(); } catch (Exception ignored) {} });
                        return;
                    }
                    LogBus.api(node, "[RETOUR-WO] WO absent de la BD ou encore PENDING — mise à jour avec l'état réel avant retour");
                } catch (Exception eValidation) {
                    LogBus.api(node, "[RETOUR-WO] validation initiale ERR (non-bloquant, poursuite normale): " + eValidation.getMessage());
                }

                // 1. Compiler le payload complet
                String ticketNo   = "";
                String saleNo     = "";
                double netL       = 0.0;
                double grossL     = 0.0;
                // ✅ Source primaire — champs stables du fragment, jamais effacés
                String woNum      = currentWoNum;
                String woIdGuid   = currentWoIdGuid;
                String payloadJson = "{}";

                // ✅ Source primaire — lecture FRAÎCHE du registre (toujours à jour,
                // même après bouton C qui ne passe pas par DeepLinkHandler)
                org.json.JSONObject freshSnap = null;

                // ✅ FIX 4 août 2026 (demande Paul : "il faut la vérité du registre") —
                // netAtDeliveryEnd/grossAtDeliveryEnd/ticketNoAtEnd sont figés par
                // DeliveryController.onDeliveryFinishedIfNeeded() exactement au moment
                // où l'état quitte RUNNING_FLOWING/RUNNING_PAUSED (fin réelle de livraison),
                // à partir du TickBus live (pas un cache). C'est la vraie dernière lecture
                // du registre — à privilégier avant api_tickSnapshot() (cache-only, peut
                // être périmé, cf. ticket 10910 : 10.5 restauré vs 10.6 réel au registre).
                try {
                    if (controller != null
                            && controller.netAtDeliveryEnd >= 0.0
                            && controller.grossAtDeliveryEnd >= 0.0) {
                        netL   = controller.netAtDeliveryEnd;
                        grossL = controller.grossAtDeliveryEnd;
                        // ✅ CORRIGÉ (27 août 2026, demande Paul — "je n'ai pas
                        // eu de update... push avec le mauvais ticket") —
                        // trouvé par log réel : ticketNoAtEnd vient d'une
                        // LECTURE FRAÎCHE DIRECTE du registre (readTicketNo23,
                        // pas cache), prise exactement quand la livraison se
                        // termine — un moment qui peut coïncider avec une
                        // instabilité de connexion (reconnexion en cours),
                        // retournant une valeur transitoire fausse (confirmé :
                        // "ticket=94" poussé vers Dataverse alors que la vraie
                        // livraison était ticket=93, tous les deux à quelques
                        // secondes d'une reconnexion). Ne fait plus confiance
                        // aveuglément — compare contre lastKnownTicketNo (déjà
                        // connu depuis le début de CETTE livraison) : un
                        // désaccord est suspect, on garde la valeur déjà
                        // établie plutôt que la lecture fraîche.
                        if (controller.ticketNoAtEnd != null
                                && !controller.ticketNoAtEnd.trim().isEmpty()) {
                            String ticketFrais = controller.ticketNoAtEnd.trim();
                            if (lastKnownTicketNo != null && !lastKnownTicketNo.trim().isEmpty()
                                    && !ticketFrais.equals(lastKnownTicketNo.trim())) {
                                LogBus.api(node, "[RETOUR-WO] MÉFIANCE — ticketNoAtEnd (lecture fraîche)="
                                    + ticketFrais + " diffère de lastKnownTicketNo (déjà établi pour cette "
                                    + "livraison)=" + lastKnownTicketNo + " — probablement une lecture "
                                    + "transitoire fausse (reconnexion en cours). Conservation de "
                                    + lastKnownTicketNo + ".");
                                ticketNo = lastKnownTicketNo.trim();
                            } else {
                                ticketNo = ticketFrais;
                            }
                        }
                        android.util.Log.i("RetourWO", "Vérité registre (fin livraison) — "
                            + "ticket=" + ticketNo + " net=" + netL + " gross=" + grossL);
                    }
                } catch (Exception ignored) {}

                // Fallback — lecture cache si netAtDeliveryEnd pas encore disponible
                // (ex. livraison terminée avant ce build, ou controller recréé entretemps)
                try {
                    if (controller != null && (netL == 0.0 && grossL == 0.0)) {
                        ApiResult sr = controller.api_tickSnapshot();
                        if (sr != null && sr.data != null) {
                            freshSnap = sr.data;
                            org.json.JSONObject result = freshSnap.optJSONObject("result");
                            if (result != null) {
                                if (ticketNo.isEmpty()) ticketNo = result.optString("ticket_no", "");
                                if (saleNo.isEmpty())   saleNo   = result.optString("sale_no",   "");
                                netL     = result.optDouble("fs_net_l",  0);
                                grossL   = result.optDouble("fs_gross_l",0);
                            }
                        }
                    }
                } catch (Exception ignored) {}

                // ✅ Fallback — lastResultJson (statique) seulement si lecture fraîche vide
                try {
                    if (ticketNo.isEmpty()) {
                        String lastJson = com.pa.lcrdemo.DeepLinkHandler.lastResultJson;
                        if (lastJson != null && !lastJson.isEmpty()) {
                            org.json.JSONObject last = new org.json.JSONObject(lastJson);
                            org.json.JSONObject payload = last.optJSONObject("payload");
                            if (payload != null) {
                                org.json.JSONObject result = payload.optJSONObject("result");
                                if (result != null) {
                                    ticketNo = result.optString("ticket_no", "");
                                    saleNo   = result.optString("sale_no",   "");
                                    netL     = result.optDouble("fs_net_l",  0);
                                    grossL   = result.optDouble("fs_gross_l",0);
                                }
                                // Fallback tick si result vide
                                if (netL == 0) {
                                    org.json.JSONObject tick = payload.optJSONObject("tick");
                                    if (tick != null) {
                                        netL   = tick.optDouble("net",   0);
                                        grossL = tick.optDouble("gross", 0);
                                    }
                                }
                            }
                        }
                    }
                    // woNum/woIdGuid viennent toujours de lastResultJson ou ActiveDeliveryStore
                    // (pas du registre — le registre ne connaît pas le WO)
                    String lastJson2 = com.pa.lcrdemo.DeepLinkHandler.lastResultJson;
                    if (lastJson2 != null && !lastJson2.isEmpty()) {
                        org.json.JSONObject last2 = new org.json.JSONObject(lastJson2);
                        woNum    = last2.optString("wonum", "");
                        woIdGuid = last2.optString("woid",  "");
                    }
                } catch (Exception ignored) {}

                // ✅ AJOUTÉ (28 août 2026, demande Paul — "on a pas le
                // produit... esti me semble que tu es plus intelligent
                // que ça") — trouvé : cette longue chaîne de replis
                // (netAtDeliveryEnd → api_tickSnapshot → lastResultJson →
                // TextViews) ne consultait JAMAIS lastKnownTicketNo — la
                // source la plus fiable, déjà établie tout au long
                // d'aujourd'hui (suivie fidèlement via onTicketInfo()).
                // Confirmé par fichier réel : "state_job":"RUNNING" (pas
                // "DONE") — le repli api_tickSnapshot() échouait
                // silencieusement, son "result" n'étant rempli qu'une
                // fois le job VRAIMENT terminé. Repli ajouté ici, avant
                // les TextViews (dernier recours le plus fragile).
                if (ticketNo.isEmpty() && lastKnownTicketNo != null && !lastKnownTicketNo.trim().isEmpty()) {
                    String ticketChoisi = lastKnownTicketNo.trim();
                    // ✅ CORRIGÉ (19 oct 2026, demande Paul — analyse tickets 61-65) —
                    // lastKnownTicketNo n'est mis à jour QUE par onTicketInfo() : il était resté à
                    // 61 (lecture de 12:22) alors que le registre affichait 62 → la livraison de
                    // 676.8 L a été enregistrée sous « 61 ». Confronte maintenant à la lecture
                    // fraîche du registre : si elle diffère ET qu'une ligne de la BD porte déjà ce
                    // ticket pour ce WO (deux lectures indépendantes concordent, ex. FILET-TERMINER
                    // l'a déjà enregistré), la valeur de lastKnownTicketNo est périmée → on prend
                    // la fraîche. Sinon on garde la règle du 27 août (méfiance d'une lecture
                    // transitoire isolée, incident 93/94).
                    try {
                        String fraisRetour = (controller != null) ? controller.api_readTicketNo23Frais() : null;
                        if (fraisRetour != null && !fraisRetour.trim().isEmpty()
                                && !fraisRetour.trim().equals(ticketChoisi)) {
                            boolean confirmeParBd = false;
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbConf =
                                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                            try {
                                confirmeParBd = dbConf.getByWoAndTicket(woNum, fraisRetour.trim()) != null;
                            } finally {
                                try { dbConf.close(); } catch (Exception ignored) {}
                            }
                            if (confirmeParBd) {
                                LogBus.api(node, "[RETOUR-WO] lastKnownTicketNo=" + ticketChoisi
                                    + " périmé — lecture fraîche du registre=" + fraisRetour.trim()
                                    + " confirmée par la BD locale, utilisée à la place");
                                ticketChoisi = fraisRetour.trim();
                            } else {
                                LogBus.api(node, "[RETOUR-WO] lecture fraîche=" + fraisRetour.trim()
                                    + " diffère de lastKnownTicketNo=" + ticketChoisi
                                    + " sans confirmation BD — lastKnownTicketNo conservé (méfiance)");
                            }
                        }
                    } catch (Exception eFraisRetour) {
                        android.util.Log.w("RetourWO", "confrontation lecture fraîche ERR (non-bloquant): " + eFraisRetour.getMessage());
                    }
                    ticketNo = ticketChoisi;
                    if (saleNo.isEmpty()) saleNo = ticketNo;
                    LogBus.api(node, "[RETOUR-WO] repli lastKnownTicketNo — ticket=" + ticketNo);
                }
                // ✅ AJOUTÉ (2 sept 2026, demande Paul — "où sont les
                // ticket_number, sales_number... dans le json envoyé à
                // dataverse sont vides") — trouvé : ni le snapshot
                // (result), ni lastKnownTicketNo n'appelaient JAMAIS
                // api_readTicketNo23Frais() — la SEULE fonction qui
                // applique le vrai repli horodatage (jamais "0", conçu
                // précisément pour ce cas : registre réinitialisé,
                // ticket=0 ET sale=0 simultanément). Sans cet appel, ce
                // cas extrême laissait ticketNo vide jusqu'aux TextViews
                // (fragile), se propageant ensuite jusqu'au résumé
                // Dataverse (patchSummaryConsolidated). Dernier repli
                // fiable ici, avant les TextViews.
                if (ticketNo.isEmpty() && controller != null) {
                    try {
                        String ticketFrais2 = controller.api_readTicketNo23Frais();
                        if (ticketFrais2 != null && !ticketFrais2.isEmpty()) {
                            ticketNo = ticketFrais2;
                            if (saleNo.isEmpty()) saleNo = ticketNo;
                            LogBus.api(node, "[RETOUR-WO] repli api_readTicketNo23Frais() — ticket=" + ticketNo);
                        }
                    } catch (Exception e) {
                        android.util.Log.w("RetourWO", "repli api_readTicketNo23Frais() ERR (non-bloquant): " + e.getMessage());
                    }
                }

                // ✅ AJOUTÉ (8 sept 2026, demande Paul — "faire un
                // parallele entre table local et json les deux doivent
                // avoir la vérité") — trouvé : cette chaîne de repli
                // (mémoire → registre frais → JSON persisté → TextViews)
                // ne consultait JAMAIS LcrDeliveryStatusDb.getLatestForWo()
                // — la vraie BD SQLite locale, écrite à l'armement ET à la
                // fin de livraison (étapes 9/12), plus fiable qu'un
                // fichier JSON qui pourrait avoir été nettoyé. Ajouté ici,
                // avant le repli JSON — la BD d'abord, le JSON seulement
                // si la BD elle-même est vide.
                if (ticketNo.isEmpty() && woNum != null && !woNum.isEmpty()) {
                    try {
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbRetourWO =
                            new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow rowRetourWO;
                        try {
                            rowRetourWO = dbRetourWO.getLatestForWo(woNum);
                        } finally {
                            try { dbRetourWO.close(); } catch (Exception ignored) {}
                        }
                        if (rowRetourWO != null && rowRetourWO.ticketNo != null && !rowRetourWO.ticketNo.trim().isEmpty()) {
                            ticketNo = rowRetourWO.ticketNo;
                            if (saleNo.isEmpty()) saleNo = rowRetourWO.saleNo != null ? rowRetourWO.saleNo : ticketNo;
                            if (netL == 0.0)   netL   = rowRetourWO.netL;
                            if (grossL == 0.0) grossL = rowRetourWO.grossL;
                            LogBus.api(node, "[RETOUR-WO] repli LcrDeliveryStatusDb.getLatestForWo() — ticket=" + ticketNo);
                        }
                    } catch (Exception eDbFallback) {
                        android.util.Log.w("RetourWO", "repli BD locale ERR (non-bloquant): " + eDbFallback.getMessage());
                    }
                }

                // ✅ AJOUTÉ (2 sept 2026, demande Paul — "on ajoute la
                // validation du json") — trouvé : ce bouton n'avait AUCUN
                // repli vers les fichiers JSON persistés (contrairement à
                // tenterRecuperationRunningFlowing()) — seulement des
                // variables en mémoire (result, lastResultJson,
                // lastKnownTicketNo), toutes perdues après un vrai crash.
                // Repli supplémentaire ici, avant les TextViews : cherche
                // dans les fichiers JSON persistés (survivent au crash),
                // par wo_num, RUNNING_FLOWING ou non.
                if (ticketNo.isEmpty() && woNum != null && !woNum.isEmpty()) {
                    try {
                        com.pa.lcr.lcp.storage.LocalDeliveryBackup.BackupMatch matchJsonRetourWO =
                            com.pa.lcr.lcp.storage.LocalDeliveryBackup.findLatestRunningFlowingByWoNum(
                                requireContext(), woNum);
                        if (matchJsonRetourWO != null) {
                            org.json.JSONObject jRetourWO = matchJsonRetourWO.json;
                            String ticketJsonRetourWO = jRetourWO.optString("ticket_no", "");
                            if (!ticketJsonRetourWO.isEmpty()) {
                                ticketNo = ticketJsonRetourWO;
                                if (saleNo.isEmpty()) saleNo = jRetourWO.optString("sale_no", ticketNo);
                                LogBus.api(node, "[RETOUR-WO] repli fichier JSON persisté — ticket=" + ticketNo);
                            }
                        }
                    } catch (Exception eJsonFallback) {
                        android.util.Log.w("RetourWO", "repli fichier JSON ERR (non-bloquant): " + eJsonFallback.getMessage());
                    }
                }

                // Fallback TextViews si tout est vide
                try {
                    if (ticketNo.isEmpty() && txtTicketNo != null)
                        ticketNo = txtTicketNo.getText().toString()
                            .replace("Ticket Number : ", "").trim();
                    if (netL == 0.0 && txtQtyNet != null)
                        netL = Double.parseDouble(
                            txtQtyNet.getText().toString().replace("NET: ", "").trim());
                    if (grossL == 0.0 && txtQtyGross != null)
                        grossL = Double.parseDouble(
                            txtQtyGross.getText().toString().replace("GROSS: ", "").trim());
                } catch (Exception ignored) {}

                // Récupérer snapshot complet du controller si encore dispo
                org.json.JSONObject snap = new org.json.JSONObject();
                try {
                    if (controller != null) {
                        ApiResult sr = controller.api_tickSnapshot();
                        if (sr != null && sr.data != null) {
                            snap = sr.data;
                            if (saleNo.isEmpty()) saleNo = snap.optString("sale_no", "");
                            org.json.JSONObject result = snap.optJSONObject("result");
                            if (result != null) {
                                if (netL == 0.0)      netL      = result.optDouble("fs_net_l",   netL);
                                if (grossL == 0.0)    grossL    = result.optDouble("fs_gross_l", grossL);
                                if (ticketNo.isEmpty()) ticketNo = result.optString("ticket_no", "");
                                if (saleNo.isEmpty())   saleNo   = result.optString("sale_no",   "");
                            }
                        }
                    }
                } catch (Exception ignored) {}

                // Récupérer woIdGuid + woNum depuis ActiveDeliveryStore en priorité
                try {
                    com.pa.lcr.lcp.storage.ActiveDeliveryStore ads =
                        new com.pa.lcr.lcp.storage.ActiveDeliveryStore(requireContext());
                    com.pa.lcr.lcp.storage.ActiveDeliveryStore.ActiveDelivery active = ads.load();
                    if (active != null) {
                        if (active.woIdGuid != null && !active.woIdGuid.isEmpty())
                            woIdGuid = active.woIdGuid;
                        if (active.woNum != null && !active.woNum.isEmpty())
                            woNum = active.woNum;
                    }
                } catch (Exception ignored) {}

                // ⚠️ Ne pas utiliser txtDeliveryUid comme fallback — contient delivery_uid pas wo_num
                // woNum doit venir de lastResultJson ou ActiveDeliveryStore uniquement
                if (woNum.isEmpty()) {
                    android.util.Log.w("RetourWO", "woNum vide — lastResultJson et ActiveDeliveryStore épuisés");
                }

                // ✅ AJOUTÉ (2 sept 2026, en revérifiant au complet comme
                // demandé — "il faut que tu te souviennes que des infos
                // sont dans les payload aussi") — trouvé : cette fonction
                // avait plusieurs replis saleNo=ticketNo, mais AUCUN dans
                // l'autre sens — et mon premier essai de correctif était
                // placé APRÈS que snap/payloadCompletReel soient déjà
                // construits, donc trop tard. Placé ici, juste avant
                // snap.put(...), pour que le payload niché reçoive aussi
                // le bon ticketNo dès sa construction.
                if (ticketNo.isEmpty() && !saleNo.isEmpty()) {
                    ticketNo = saleNo;
                    LogBus.api(node, "[RETOUR-WO] repli final ticketNo=saleNo — ticket=" + ticketNo);
                }
                snap.put("ticketNo", ticketNo);
                snap.put("saleNo",   saleNo);
                snap.put("netL",     netL);
                snap.put("grossL",   grossL);
                snap.put("woNum",    woNum);
                snap.put("woIdGuid", woIdGuid);
                payloadJson = snap.toString();
                // ✅ RESTAURÉ (28 août 2026) — déclaration perdue par
                // erreur lors d'une restructuration précédente. Repli sur
                // le tick (payloadJson) si l'enrichissement via
                // api_registerValidate() échoue plus loin.
                String payloadCompletReel = payloadJson;

                // 2. Écrire dans LcrDeliveryStatusDb — vérifier si ticket déjà enregistré
                // ✅ FIX CRITIQUE (11 août 2026, demande Paul — fuite de
                // connexion SQLite confirmée dans un vrai logcat, "was
                // leaked! Please fix your application...") — rien
                // n'entourait ce bloc entre la création et le close() plus
                // bas (ligne d'origine ~2779) : si getLatestForWo,
                // updateDelivery ou insertDelivery levait une exception,
                // close() ne se déclenchait jamais. Ce bloc s'exécute à
                // CHAQUE fin de livraison (retournerAuWorkOrder) — le
                // risque était réel, pas théorique.
                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb lcrDb =
                    new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                try {
                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow existing =
                    lcrDb.getLatestForWo(woNum);
                if (existing != null && !ticketNo.isEmpty() && ticketNo.equals(existing.ticketNo)) {
                    // Ticket déjà enregistré — mettre à jour si netL = 0
                    if (existing.netL == 0 && netL > 0) {
                        android.content.ContentValues cvUpdate = new android.content.ContentValues();
                        cvUpdate.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_NET_L,   netL);
                        cvUpdate.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_GROSS_L, grossL);
                        cvUpdate.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_WO_ID_GUID, woIdGuid);
                        if (!getCurrentStopId().isEmpty()) {
                            cvUpdate.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_STOPID, getCurrentStopId());
                        }
                        if (!getCurrentProductId().isEmpty()) {
                            cvUpdate.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_PRODUCTID, getCurrentProductId());
                        }
                        lcrDb.updateDelivery(existing.id, cvUpdate);
                        android.util.Log.i("RetourWO", "Ticket " + ticketNo
                            + " mis a jour — net=" + netL + " gross=" + grossL);
                    } else {
                        android.util.Log.i("RetourWO", "Ticket " + ticketNo
                            + " deja enregistre (id=" + existing.id + ") — skip INSERT");
                    }
                } else {
                    // Même recherche RegisterProductStore déjà établie
                    // ailleurs aujourd'hui (récupération, annulation) —
                    // garantit la même richesse d'info peu importe si
                    // l'enrichissement principal réussit ou pas.
                    int produitRetour = getPendingProduct();
                    double presetRetour = 0;
                    if (edtPreset != null) {
                        String presetTxtRetour = edtPreset.getText().toString().trim();
                        try { if (!presetTxtRetour.isEmpty()) presetRetour = Double.parseDouble(presetTxtRetour); } catch (Exception ignored) {}
                    }
                    String descRetour = "";
                    String codeRetour = "";
                    int typeRetour = -1;
                    try {
                        com.pa.lcr.lcp.storage.RegisterProductStore prodStoreRetour =
                            new com.pa.lcr.lcp.storage.RegisterProductStore(requireContext());
                        java.util.List<com.pa.lcr.lcp.storage.RegisterProductStore.Row> lignesRetour =
                            prodStoreRetour.getAll(serialFromArgs, node);
                        if (lignesRetour.isEmpty()) lignesRetour = prodStoreRetour.getAll(serialFromArgs);
                        for (com.pa.lcr.lcp.storage.RegisterProductStore.Row ligneRetour : lignesRetour) {
                            if (ligneRetour.noteIdx == produitRetour) {
                                descRetour = ligneRetour.description;
                                codeRetour = ligneRetour.productCode;
                                typeRetour = ligneRetour.productType;
                                break;
                            }
                        }
                        // ✅ CORRIGÉ (28 août 2026, demande Paul — "ouvre plus
                        // grand ton analyse... c'est critique") — trouvé :
                        // ces champs n'étaient mis QU'au niveau racine de
                        // backupPayload, JAMAIS à l'intérieur de
                        // payload_complet (payloadCompletReel, une
                        // variable séparée) — là où TOUTES les fonctions
                        // de reconstruction les cherchent réellement
                        // (payload.optInt("active_product", -1), etc.).
                        // Un fichier écrit par CETTE fonction était donc
                        // invisible pour toute tentative de reconstruction
                        // future. Injecté maintenant aussi dans
                        // payloadCompletReel lui-même.
                        try {
                            org.json.JSONObject pInterne = new org.json.JSONObject(payloadCompletReel);
                            pInterne.put("active_product", produitRetour);
                            pInterne.put("active_product_description", descRetour);
                            pInterne.put("active_product_code", codeRetour);
                            pInterne.put("active_product_type", typeRetour);
                            pInterne.put("preset_requested", presetRetour);
                            payloadCompletReel = pInterne.toString();
                        } catch (Exception e) {
                            android.util.Log.w("RetourWO", "Injection produit dans payload_complet ERR (non-bloquant): " + e.getMessage());
                        }
                    } catch (Exception e) {
                        android.util.Log.w("RetourWO", "Recherche produit (retour WO) ERR (non-bloquant): " + e.getMessage());
                    }
                    android.content.ContentValues cv =
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.construireLivraisonComplete(
                            null, woNum, woIdGuid, ticketNo, saleNo,
                            netL, grossL, serialFromArgs, node, (tabTransportKey != null ? tabTransportKey.trim() : ""),
                            produitRetour, descRetour, codeRetour, typeRetour, presetRetour,
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_ORIGINAL,
                            "LIVRAISON",
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING,
                            payloadCompletReel, getCurrentStopId(), getCurrentProductId());
                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SOURCE, "REGISTRE");
                    long localId = lcrDb.insertDelivery(cv);
                    android.util.Log.i("RetourWO", "Delivery sauvegardée localId=" + localId
                        + " wo=" + woNum + " net=" + netL + " gross=" + grossL);

                    // ✅ RESTAURÉ (28 août 2026) — déclaration perdue par
                    // erreur lors d'une restructuration précédente — même
                    // fonction partagée que cv, juste au-dessus.
                    org.json.JSONObject backupPayload =
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.construireJsonLivraisonComplet(
                            null, woNum, woIdGuid, ticketNo, saleNo,
                            netL, grossL, serialFromArgs, node, (tabTransportKey != null ? tabTransportKey.trim() : ""),
                            produitRetour, descRetour, codeRetour, typeRetour, presetRetour,
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_ORIGINAL,
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING,
                            payloadCompletReel, getCurrentStopId(), getCurrentProductId());
                    backupPayload.put("backup_ts", System.currentTimeMillis());
                    backupPayload.put("payload_complet", payloadCompletReel);
                    // ✅ AJOUTÉ (11 août 2026, demande Paul — "ajoute-le au
                    // JSON aussi, ça fait pas de mal") — même valeur que
                    // celle mise en BD locale juste au-dessus
                    // (SYNC_PENDING à l'écriture) — permet de savoir si
                    // c'est pending ou pas directement depuis le JSON,
                    // sans avoir à recroiser avec la BD locale (utile
                    // puisque le JSON survit à une désinstallation, pas la
                    // BD locale — mais s'efface lui-même après 7 jours).
                    backupPayload.put("sync_status",
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING);
                    com.pa.lcr.lcp.storage.LocalDeliveryBackup.backupDeliveryAsync(
                        requireContext().getApplicationContext(), woNum, ticketNo, backupPayload);
                    // ✅ AJOUTÉ (16 oct 2026, demande Paul — "dès que j'ai le JSON de fin de livraison,
                    // celui du running_flowing est supprimé") — même règle que le deep link
                    // (DeepLinkHandler) : le fichier nommé par jobId est redondant dès que le fichier
                    // final (nommé par le ticket) est écrit. jobId lu dans le même payload.
                    try {
                        String jobIdRunning = new org.json.JSONObject(payloadCompletReel).optString("jobId", "");
                        if (!jobIdRunning.isEmpty() && !jobIdRunning.equals(ticketNo)) {
                            com.pa.lcr.lcp.storage.LocalDeliveryBackup.deleteArmementBackupAsync(
                                requireContext().getApplicationContext(), woNum, jobIdRunning);
                        }
                    } catch (Exception ignoredJobIdRunning) {}
                }
                } catch (Exception e) {
                    android.util.Log.w("RetourWO", "Backup local ERR (non-bloquant): " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(node, "RegisterTabFragment.Backup", e); } catch (Exception ignored) {}
                }

                // 3. Tenter push MSAL vers Dataverse
                // ✅ (fix 31 juillet 2026, demande Paul : "il ne doit JAMAIS concurrencer
                // aucun processus") — même verrou global que le pull Dataverse, pour garantir
                // qu'aucune opération MSAL ne tourne jamais en parallèle d'une autre.
                // Semaphore(1) — PAS ReentrantLock (voir MsalTokenProvider pour le
                // raisonnement : acquire()/release() peuvent se faire sur des threads
                // différents, ce qu'un ReentrantLock interdit).
                try {
                    com.pa.lcrdemo.auth.MsalTokenProvider.MSAL_SERIAL_LOCK.acquire();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    android.util.Log.w("RetourWO", "Push Dataverse annulé — acquire() interrompu");
                    return;
                }
                try {
                    com.pa.lcrdemo.auth.MsalTokenProvider msal =
                        new com.pa.lcrdemo.auth.MsalTokenProvider(requireContext());
                    final String[] tokenHolder = {null};
                    final java.util.concurrent.CountDownLatch latch =
                        new java.util.concurrent.CountDownLatch(1);
                    msal.init(new com.pa.lcrdemo.auth.MsalTokenProvider.InitCallback() {
                        @Override public void onReady() {
                            msal.acquireTokenSilentFromWorker(
                                new com.pa.lcrdemo.auth.MsalTokenProvider.TokenCallback() {
                                    @Override public void onSuccess(String token) {
                                        tokenHolder[0] = token;
                                        latch.countDown();
                                    }
                                    @Override public void onError(Exception e) {
                                        android.util.Log.w("RetourWO", "Token silent ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(node, "RegisterTabFragment.Token", e); } catch (Exception ignored) {}
                                        latch.countDown();
                                    }
                                });
                        }
                        @Override public void onError(Exception e) {
                            android.util.Log.w("RetourWO", "MSAL init ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(node, "RegisterTabFragment.MSAL", e); } catch (Exception ignored) {}
                            latch.countDown();
                        }
                    });
                    latch.await(8, java.util.concurrent.TimeUnit.SECONDS);
                    if (tokenHolder[0] != null) {
                        com.pa.lcrdemo.dataverse.LcrDeliverySync.pushPending(
                            requireContext(), tokenHolder[0]);
                        android.util.Log.i("RetourWO", "Push Dataverse OK");

                        // ✅ PATCH final consolidé — toutes les livraisons du WO
                        // pushPending() envoie chaque row individuellement
                        // Ce PATCH final garantit que msdyn_workordersummary a le payload complet
                        try {
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb lcrFinal =
                                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                            java.util.List<com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow> allRows;
                            try {
                                allRows = lcrFinal.getAllForWo(woNum);
                            } finally {
                                try { lcrFinal.close(); } catch (Exception ignored) {}
                            }
                            org.json.JSONArray livraisons = new org.json.JSONArray();
                            for (com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow r : allRows) {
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
                            // ✅ Lire woIdGuid depuis LcrDeliveryStatusDb — source de vérité
                            // La première livraison du WO a le GUID sauvegardé depuis le deep link
                            // Toutes les livraisons du même WO partagent le même GUID
                            String patchGuid = "";
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb lcrGuid = null;
                            try {
                                lcrGuid = new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                                java.util.List<com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow> allForGuid =
                                    lcrGuid.getAllForWo(woNum);
                                for (com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow r : allForGuid) {
                                    if (r.woIdGuid != null && !r.woIdGuid.isEmpty()) {
                                        patchGuid = r.woIdGuid;
                                        break;
                                    }
                                }
                            } catch (Exception ignored) {
                            } finally {
                                if (lcrGuid != null) { try { lcrGuid.close(); } catch (Exception ignored) {} }
                            }
                            android.util.Log.i("RetourWO", "patchGuid=" + patchGuid + " rows=" + livraisons.length());
                            if (livraisons.length() > 0 && !patchGuid.isEmpty()) {
                                com.pa.lcrdemo.dataverse.WorkOrderUpdater.patchSummaryConsolidated(
                                    tokenHolder[0], patchGuid, woNum, livraisons);
                                android.util.Log.i("RetourWO", "Patch final consolidé OK — "
                                    + livraisons.length() + " livraisons");
                            }
                        } catch (Exception ePatch) {
                            android.util.Log.w("RetourWO", "Patch final ERR (probablement hors ligne) — "
                                + "mise en file pour retry automatique: " + ePatch.getMessage());
                            // ✅ FIX : avant, cette erreur était juste loguée — rien n'était
                            // mis en file, donc le dialogue qui promet "sera envoyé dès que
                            // le réseau revient" mentait. On met maintenant en file via
                            // DeliveryResultQueueDb (même mécanisme que DeliverySyncWorker),
                            // marqué "consolidated" pour que le retry utilise bien
                            // patchSummaryConsolidated() (avec fusion+ETag) et pas la version
                            // simple qui écraserait l'historique.
                            try {
                                org.json.JSONObject queuePayload = new org.json.JSONObject();
                                queuePayload.put("consolidated", true);
                                queuePayload.put("workOrderId", woIdGuid != null ? woIdGuid : "");
                                queuePayload.put("woNum", woNum != null ? woNum : "");
                                String queueUid = (woNum != null ? woNum : "wo") + "-consolidated-"
                                    + System.currentTimeMillis();
                                queuePayload.put("deliveryUid", queueUid);
                                com.pa.lcrdemo.dataverse.DeliveryResultQueueDb queueDbRetry =
                                    new com.pa.lcrdemo.dataverse.DeliveryResultQueueDb(requireContext());
                                try {
                                    queueDbRetry.upsertPending(queueUid, queuePayload.toString());
                                } finally {
                                    try { queueDbRetry.close(); } catch (Exception ignored) {}
                                }
                                com.pa.lcrdemo.dataverse.DeliverySyncScheduler.triggerNow(requireContext());
                                android.util.Log.i("RetourWO", "Mise en file OK — retry via DeliverySyncWorker dès réseau dispo");
                            } catch (Exception eQueue) {
                                android.util.Log.w("RetourWO", "Mise en file ERR: " + eQueue.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(node, "RegisterTabFragment.Mise", eQueue); } catch (Exception ignored) {}
                            }
                        }
                    } else {
                        android.util.Log.w("RetourWO", "Pas de token — données en PENDING local");
                    }
                } catch (Exception e) {
                    android.util.Log.w("RetourWO", "Push Dataverse ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(node, "RegisterTabFragment.Push", e); } catch (Exception ignored) {}
                } finally {
                    com.pa.lcrdemo.auth.MsalTokenProvider.MSAL_SERIAL_LOCK.release();
                } // fin verrou MSAL_SERIAL_LOCK

                // 4. Effacer ActiveDeliveryStore
                try {
                    new com.pa.lcr.lcp.storage.ActiveDeliveryStore(requireContext()).clear();
                } catch (Exception ignored) {}

                // 4b. Vérifier si des livraisons sont encore PENDING après le push
                int pendingCount = 0;
                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb lcrCheck = null;
                try {
                    lcrCheck = new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                    java.util.List<com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow> pendingRows =
                        lcrCheck.getPendingDeliveries();
                    // Filtrer seulement les PENDING pour ce WO
                    for (com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow r : pendingRows) {
                        if (woNum != null && woNum.equals(r.woNum)) pendingCount++;
                    }
                } catch (Exception ignored) {
                } finally {
                    if (lcrCheck != null) { try { lcrCheck.close(); } catch (Exception ignored) {} }
                }

                // 5. Retour FSM
                final String fWoIdGuid  = woIdGuid;
                final int    fPending   = pendingCount;
                ui.post(() -> {
                    if (!isAdded() || getView() == null) return;
                    if (fPending > 0) {
                        // Livraisons non synchronisées — avertir sans bloquer
                        new android.app.AlertDialog.Builder(requireContext())
                            .setTitle("Donnees en attente de sync")
                            .setMessage(fPending + " livraison(s) pas encore envoyee(s) a Dataverse."
                                + " Elles seront envoyees des que le reseau revient."
                                + "\n\nVoulez-vous retourner quand meme ?")
                            .setCancelable(false)
                            .setPositiveButton("Retourner quand même", (d, w) -> {
                                try { if (getActivity() != null) getActivity().finish(); }
                                catch (Exception ignored) {}
                            })
                            .setNegativeButton("Attendre la sync", (d, w) -> {
                                if (btnRetourWO != null) btnRetourWO.setEnabled(true);
                            })
                            .show();
                    } else {
                        try {
                            android.util.Log.i("RetourWO", "finish() → FSM woId=" + fWoIdGuid);
                            if (getActivity() != null) getActivity().finish();
                        } catch (Exception e) {
                            android.util.Log.e("RetourWO", "finish() ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(node, "RegisterTabFragment.finish", e); } catch (Exception ignored) {}
                        } finally {
                            if (btnRetourWO != null) btnRetourWO.setEnabled(true);
                        }
                    }
                });

            } catch (Exception e) {
                android.util.Log.e("RetourWO", "retournerAuWorkOrder ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(node, "RegisterTabFragment.retournerAuWorkOrder", e); } catch (Exception ignored) {}
                ui.post(() -> {
                    android.widget.Toast.makeText(requireContext(),
                        "Erreur retour WO: " + e.getMessage(),
                        android.widget.Toast.LENGTH_SHORT).show();
                    if (btnRetourWO != null) btnRetourWO.setEnabled(true);
                });
            }
        });
    }

    private void refreshLogView() {
        if (txtLog == null) return;
        if (cbShowLog == null || !cbShowLog.isChecked()) return;
        long now0 = System.currentTimeMillis();
        if (logUserScrolling && now0 < logUserScrollUntilMs) return;
        if (Looper.myLooper() != Looper.getMainLooper()) { ui.post(this::refreshLogView); return; }
        if (!isAdded() || getView() == null) return;
        List<LogBus.LogEvent> events = LogBus.snapshotForNode(node, TAB_LOG_MAX_LINES);
        if (logViewSinceMs > 0) {
            ArrayList<LogBus.LogEvent> filtered = new ArrayList<>(events.size());
            for (LogBus.LogEvent e : events) { if (e.ts >= logViewSinceMs) filtered.add(e); }
            events = filtered;
        }
        // ✅ FIX CRITIQUE (12 août 2026, demande Paul — voir commentaire sur
        // lastRenderedLogTs) — si le filigrane a changé (nouveau "depuis" /
        // premier affichage / TextView vidé ailleurs), reconstruction
        // complète nécessaire UNE fois. Sinon, n'ajoute que les événements
        // strictement plus récents que la dernière ligne déjà affichée —
        // append() au lieu de setText(), évitant un re-layout complet du
        // TextView à chaque rafraîchissement.
        boolean rebuildComplet = (lastRenderedLogTs == 0L) || (logViewSinceMs > lastRenderedLogTs);
        if (rebuildComplet) {
            txtLog.setText(LogBus.buildText(events));
        } else {
            ArrayList<LogBus.LogEvent> nouveaux = new ArrayList<>();
            for (LogBus.LogEvent e : events) { if (e.ts > lastRenderedLogTs) nouveaux.add(e); }
            if (!nouveaux.isEmpty()) {
                String texteAjoute = LogBus.buildText(nouveaux);
                if (!texteAjoute.isEmpty()) txtLog.append(texteAjoute);
            }
        }
        if (!events.isEmpty()) {
            lastRenderedLogTs = events.get(events.size() - 1).ts;
        }
    }

    private String ts(String msg) { if (!logTsEnabled) return msg; return uiTs() + " " + msg; }

    private String uiTs() {
        return new SimpleDateFormat("HH:mm:ss.SSS", Locale.CANADA_FRENCH)
                .format(new Date(System.currentTimeMillis()));
    }

    private static double parseDouble(String s, double def) {
        try { return Double.parseDouble(s.trim()); } catch (Exception e) { return def; }
    }

    private static String safeMsg(Exception e) {
        if (e == null) return "";
        String m = e.getMessage();
        return (m == null) ? e.getClass().getSimpleName() : m;
    }

    public static RegisterTabFragment newInstance(int node, int from, String serialId, String transportKey) {
        RegisterTabFragment f = new RegisterTabFragment();
        Bundle b = new Bundle();
        b.putInt(ARG_NODE, node);
        b.putInt(ARG_FROM, from);
        if (serialId != null) b.putString(ARG_SERIAL, serialId);
        if (transportKey != null) b.putString(ARG_TRANSPORT, transportKey);
        f.setArguments(b);
        return f;
    }

    /**
     * ✅ Appelé dans chaque catch qui attrape une erreur LCP/BT.
     * Si c'est une erreur de connexion → affiche immédiatement l'écran de diagnostic.
     */
    /**
     * ✅ Vérifie que le transport io est ouvert avant toute action sur le registre.
     * Si fermé → déclenche immédiatement l'écran de diagnostic.
     * @return true si io est ouvert, false si diagnostic lancé
     */
    // ✅ POINT D'ENTRÉE UNIFIÉ (demandé) : Status(B), Connect LCP et Reconnect
    // valident maintenant le TRANSPORT ET LE REGISTRE PRÉCIS (node+serial) —
    // pas juste un flag passif (io.isOpen()) qui peut mentir. On envoie une
    // VRAIE commande Status (api_tickSnapshot) comme test définitif. Si CETTE
    // commande échoue aussi, la déconnexion est confirmée à 100% — pas une
    // supposition basée sur un compteur de timeouts passifs.
    // Tourne TOUJOURS en arrière-plan (jamais sur le thread UI).
    private void validerTransportEtRegistrePuis(String contexte, Runnable onSuccess) {
        safeBg(() -> {
            boolean ok = false;
            String raison = "";
            try {
                if (tabTransportKey == null || tabTransportKey.trim().isEmpty()) {
                    raison = "transport inconnu";
                } else {
                    com.pa.lcr.lcp.transport.TransportIo io =
                        MediaTransportManager.get(requireContext()).getByKey(tabTransportKey);
                    if (io == null || !io.isOpen()) {
                        raison = "transport fermé (" + tabTransportKey + ")";
                    } else if (controller == null) {
                        raison = "controller null";
                    } else {
                        // ✅ FIX (l'erreur signalée) : api_tickSnapshot() ne fait
                        // AUCUNE IO réelle — c'est une lecture de CACHE qui
                        // retourne TOUJOURS ok=1, peu importe l'état réel de la
                        // connexion. Ça ne validait absolument rien. La vraie
                        // commande synchrone qui fait de l'IO réelle et peut
                        // réellement échouer est api_registerValidate() — elle
                        // lit le VRAI statut du registre (readFullStatus) et
                        // retourne fail() sur une vraie exception LCP.
                        com.pa.lcr.lcp.ApiResult r = controller.api_registerValidate(
                                null, node, serialFromArgs, null, null);
                        // ✅ IMPORTANT : api_registerValidate() peut aussi échouer
                        // pour des raisons LÉGITIMES (ticket en attente, livraison
                        // active, mauvais serial) — ce ne sont PAS des signes de
                        // déconnexion. Seul err="ERR_LCP_CONNECT_FAILED" indique
                        // une vraie panne de communication. Les autres échecs sont
                        // des états métier normaux, pas une raison de diagnostiquer.
                        boolean vraieDeconnexion = r != null && r.code != 1
                                && com.pa.lcr.lcp.RegisterValidator.Codes.ERR_LCP_CONNECT_FAILED.equals(r.err);
                        ok = (r != null && r.code == 1) || (r != null && !vraieDeconnexion);
                        raison = (r != null) ? ("err=" + r.err + " msg=" + r.msg) : "r=null";
                    }
                }
            } catch (Exception e) {
                raison = "exception: " + e.getMessage();
            }
            android.util.Log.i("RegisterTabFragment", "validerTransportEtRegistrePuis [" + contexte
                    + "]: node=" + node + " serial=" + serialFromArgs + " transport=" + tabTransportKey
                    + " -> " + (ok ? "OK" : "ÉCHEC (" + raison + ")"));
            if (ok) {
                if (onSuccess != null) ui.post(onSuccess);
            } else {
                // ✅ CORRIGÉ (9 sept 2026, demande Paul — "entre la connexion
                // bt vers usb, j'ai fait reconnect ça été bloqué, j'ai
                // supprimé le tab il a bien fonctionné") — trouvé, avec
                // certitude : cette fonction ne vérifiait que
                // tabTransportKey, le transport FIGÉ sur lequel ce tab a
                // été créé à l'origine — jamais si le même registre était
                // maintenant disponible sur un AUTRE transport. La
                // suppression du tab fonctionnait parce qu'elle repasse
                // par upsertRegisterTabFromScan() (la reprise
                // cross-transport ajoutée plus tôt ce soir) — pas
                // "Reconnect", qui restait coincé à ressusciter le
                // transport mort indéfiniment. Avant d'abandonner, essaie
                // maintenant le vrai registre peu importe le transport
                // (api_registerConnectAuto(), déjà transport-agnostique et
                // corrigé ce soir pour prioriser l'USB réellement ouvert
                // sur un pointeur périmé).
                String fRaisonInitiale = raison;
                boolean trouveSurAutreTransport = false;
                try {
                    com.pa.lcr.lcp.MultiRegisterApiFacadeImpl facadeReconnect =
                        new com.pa.lcr.lcp.MultiRegisterApiFacadeImpl(requireContext());
                    com.pa.lcr.lcp.ApiResult ra = facadeReconnect.api_registerConnectAuto(serialFromArgs, node);
                    if (ra != null && ra.code == 1) {
                        trouveSurAutreTransport = true;
                        android.util.Log.i("RegisterTabFragment", "validerTransportEtRegistrePuis [" + contexte
                            + "]: transport figé (" + tabTransportKey + ") mort, mais registre retrouvé "
                            + "sur un autre transport via api_registerConnectAuto()");
                        LogBus.api(node, "[" + contexte + "] transport figé mort — registre retrouvé sur un autre transport, reconnexion réussie");
                        // ✅ CORRIGÉ (9 sept 2026, demande Paul — "sur le
                        // reconnect je récupère une partie mais le net
                        // gross est 0... si je fais supprimer tout revient
                        // correctement") — trouvé : retrouver le registre
                        // sur le nouveau transport ne suffisait pas —
                        // upsertRegisterTabFromScan() (le chemin qui
                        // fonctionne, via suppression du tab) va plus loin
                        // et relance la VRAIE reprise de livraison
                        // (reprendreLivraisonEnAttente(), qui retrouve
                        // net/gross/ticket via pollJobUntilDone()). Même
                        // mécanisme exact ici, pour que "Reconnect" fasse
                        // vraiment la même chose que la suppression du tab.
                        try {
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbReconnect =
                                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow rowReconnect;
                            try {
                                rowReconnect = dbReconnect.getRunningFlowingSafetyNet(null, serialFromArgs);
                            } finally {
                                try { dbReconnect.close(); } catch (Exception ignored) {}
                            }
                            if (rowReconnect != null && rowReconnect.jobId != null && !rowReconnect.jobId.isEmpty()
                                    && rowReconnect.lcrnode == node) {
                                android.util.Log.i("RegisterTabFragment", "validerTransportEtRegistrePuis [" + contexte
                                    + "]: livraison RUNNING_FLOWING non résolue trouvée — relance de la vraie reprise (jobId="
                                    + rowReconnect.jobId + ")");
                                MainActivity mainReconnect = (MainActivity) getActivity();
                                if (mainReconnect != null && mainReconnect.getDeepLinkHandler() != null) {
                                    mainReconnect.getDeepLinkHandler().reprendreLivraisonEnAttente(
                                        rowReconnect.jobId, node, rowReconnect.woNum, rowReconnect.woIdGuid,
                                        serialFromArgs, tabTransportKey != null ? tabTransportKey.trim() : "");
                                }
                            }
                        } catch (Exception eReprise) {
                            android.util.Log.w("RegisterTabFragment", "validerTransportEtRegistrePuis [" + contexte
                                + "]: reprise après reconnexion ERR (non-bloquant): " + eReprise.getMessage());
                        }
                    }
                } catch (Exception eReconnect) {
                    android.util.Log.w("RegisterTabFragment", "validerTransportEtRegistrePuis [" + contexte
                        + "]: repli api_registerConnectAuto() ERR: " + eReconnect.getMessage());
                }
                if (trouveSurAutreTransport) {
                    if (onSuccess != null) ui.post(onSuccess);
                    return;
                }
                final String fRaison = fRaisonInitiale;
                surErreurConnexion(
                    new java.io.IOException("Validation transport+registre échouée (node=" + node
                        + " serial=" + serialFromArgs + "): " + fRaison),
                    contexte);
            }
        });
    }

    private boolean verifierIoAvantAction(String contexte) {
        // ✅ AJOUTÉ (11 août 2026, demande Paul — "si je clique on revient
        // à la normal") — point d'entrée commun à la plupart des actions
        // du tab (boutons) — remet immédiatement le keep-alive à son délai
        // normal, peu importe combien de temps il avait étiré pendant
        // l'inactivité.
        try {
            RegisterSessionManager.get(requireContext()).notifierInteractionUtilisateur(tabTransportKey, node);
        } catch (Exception ignored) {}
        try {
            // ✅ FIX (bétonnage) : si tabTransportKey est null/vide, l'ancien code
            // sautait la vérification ENTIÈREMENT et retournait true par défaut —
            // laissant croire que tout va bien alors qu'on ne sait même pas à quel
            // transport se fier. Plus aucun cas ne passe sans vérification réelle.
            if (tabTransportKey == null || tabTransportKey.trim().isEmpty()) {
                android.util.Log.w("RegisterTabFragment", "verifierIoAvantAction [" + contexte
                        + "]: tabTransportKey vide/null — transport inconnu, diagnostic forcé");
                surErreurConnexion(
                    new java.io.IOException("Transport inconnu (tabTransportKey vide) — BT/USB débranché"),
                    contexte);
                return false;
            }
            com.pa.lcr.lcp.transport.TransportIo io =
                MediaTransportManager.get(requireContext()).getByKey(tabTransportKey);
            if (io == null || !io.isOpen()) {
                android.util.Log.w("RegisterTabFragment", "verifierIoAvantAction [" + contexte
                        + "]: io=" + (io == null ? "null" : "fermé") + " pour transport=" + tabTransportKey);
                surErreurConnexion(
                    new java.io.IOException("Transport fermé — BT/USB débranché"),
                    contexte);
                return false;
            }
        } catch (Exception e) {
            android.util.Log.w("RegisterTabFragment", "verifierIoAvantAction [" + contexte
                    + "]: exception " + e.getMessage());
            surErreurConnexion(e, contexte);
            return false;
        }
        return true;
    }

    /** Extrait la MAC depuis tabTransportKey ("BT:AA:BB:.."), ou "" si le
     *  transport n'est pas Bluetooth (USB / TCP). */
    private String macDepuisTransportKey() {
        try {
            String k = tabTransportKey;
            if (k != null && k.toUpperCase().startsWith("BT:")) return k.substring(3).trim();
        } catch (Exception ignored) {}
        return "";
    }

    private void surErreurConnexion(Exception e, String contexte) {
        android.util.Log.w("RegisterTabFragment", "surErreurConnexion [" + contexte + "]: "
            + (e != null ? e.getMessage() : "null"));
        // ✅ FIX (11 août 2026, demande Paul — "je te demande d'enlever le
        // diagnostic sur STATUS_B, ça obstrue ce qu'on cherche") — un échec
        // sur un clic manuel STATUS_B déclenchait tout le diagnostic forcé
        // (validerConnexion + lancerDiagnosticForce), ajoutant une rafale de
        // trafic et de bruit supplémentaire exactement pendant les périodes
        // où on essaie d'observer ce qui se passe réellement — contribuant
        // potentiellement lui-même à la collision qu'on essaie de
        // diagnostiquer. L'échec reste loggé (ligne ci-dessus), mais ne
        // déclenche plus de diagnostic en cascade pour ce contexte précis.
        // Le diagnostic automatique sur vraie déconnexion (AUTO_DISCONNECTED)
        // n'est PAS affecté — seulement ce contexte spécifique.
        if ("STATUS_B".equals(contexte)) {
            return;
        }
        if (com.pa.lcrdemo.RegisterConnectionHelper.estErreurConnexion(e)) {
            // ✅ FIX (bétonnage définitif) : validerConnexion() était appelée
            // SYNCHRONE sur le thread UI (puisque surErreurConnexion est
            // déclenchée directement depuis les clics de boutons). Si
            // validerConnexion() levait n'importe quelle exception AVANT
            // d'atteindre son propre new Thread(...) interne, elle était
            // avalée SILENCIEUSEMENT ici — "aucune réaction" à l'écran, sans
            // même une ligne dans le logcat. Toute cette étape passe
            // maintenant par son propre thread, avec logging explicite de
            // toute exception, pour qu'un échec ne soit plus jamais invisible.
            final String fContexte = contexte;
            new Thread(() -> {
                try {
                    if (getActivity() instanceof com.pa.lcrdemo.MainActivity
                            && requireActivity() instanceof com.pa.lcrdemo.MainActivity) {
                        android.util.Log.i("RegisterTabFragment", "surErreurConnexion [" + fContexte
                                + "]: appel validerConnexion — transportKey=" + tabTransportKey
                                + " node=" + node + " serial=" + serialFromArgs + " wo=" + currentWoNum);
                        new com.pa.lcrdemo.RegisterConnectionHelper(
                            (com.pa.lcrdemo.MainActivity) requireActivity())
                            .validerConnexion(
                                tabTransportKey != null ? tabTransportKey : "",
                                node,
                                serialFromArgs != null ? serialFromArgs : "",
                                currentWoNum != null ? currentWoNum : "",
                                // ✅ FIX : contexte deep link relayé jusqu'au diagnostic,
                                // sans quoi la relance automatique de la livraison ne peut
                                // pas se déclencher après une reconnexion réussie.
                                currentWoIdGuid != null ? currentWoIdGuid : "",
                                currentProduit  != null ? currentProduit  : "",
                                currentPreset   != null ? currentPreset   : "",
                                macDepuisTransportKey(),
                                (getActivity() instanceof com.pa.lcrdemo.MainActivity)
                                    ? ((com.pa.lcrdemo.MainActivity) getActivity()).getDeepLinkHandler()
                                    : null);
                    } else {
                        android.util.Log.w("RegisterTabFragment", "surErreurConnexion [" + fContexte
                                + "]: activité indisponible — diagnostic annulé");
                    }
                } catch (Exception ex) {
                    android.util.Log.e("RegisterTabFragment", "surErreurConnexion [" + fContexte
                            + "]: EXCEPTION pendant validerConnexion — " + ex, ex);
                }
            }).start();
        } else {
            android.util.Log.w("RegisterTabFragment", "surErreurConnexion [" + contexte
                    + "]: estErreurConnexion() a retourné false — diagnostic NON déclenché pour " + e);
        }
    }

    private void reportMediaOffToApi(String origin, String detail) {
        try {
            if (getActivity() instanceof MainActivity) {
                ((MainActivity) getActivity()).reportMediaNotReadyFromTab(node, serialFromArgs, tabTransportKey, origin, detail);
            }
        } catch (Exception ignored) {}
    }
    private int getPendingProduct() {
        if (spnProduct != null) {
            String txt = spnProduct.getText().toString().trim();
            if (!txt.isEmpty()) {
                String num = txt.contains(" - ") ? txt.substring(0, txt.indexOf(" - ")).trim() : txt;
                try { return Integer.parseInt(num); } catch (Exception ignored) {}
            }
        }
        return 1;
    }

    public String getSerialFromArgs() { return serialFromArgs; }

    public int getNodeFromArgs() {
        Bundle a = getArguments();
        return a != null ? a.getInt(ARG_NODE, 250) : 250;
    }

    // ── Resolve (btnA) ───────────────────────────────────────────────────────────────
    // ── Bouton C — nouvelle livraison ─────────────────────────────────
    /** Appelé par DeepLinkHandler via MainActivity quand le tab existe déjà
     *  Même comportement que le bouton C mais avec préfill du WO */
    public void startNewDeliveryCFromDeepLink(String woNum, String woIdGuid,
            String produit, String presetStr) {
        // Préfiller
        if (woNum != null && !woNum.isEmpty()) {
            final boolean woDifferent = !woNum.equals(currentWoNum);
            currentWoNum = woNum;
            if (woDifferent) { // 3 nov 2026 : l'ancien total appartenait à un autre WO
                ui.post(() -> {
                    if (txtWoCumulNet   != null) txtWoCumulNet.setText("Total NET: 0.0 L");
                    if (txtWoCumulGross != null) txtWoCumulGross.setText("Total GROSS: 0.0 L");
                    if (txtWoCumulCount != null) txtWoCumulCount.setText("Aucune livraison");
                    rafraichirCumulWo(true);
                });
            }
            woNumFromDirectSource = true;
            lastTicketDetected = "";
        }
        if (woIdGuid != null && !woIdGuid.isEmpty()) currentWoIdGuid = woIdGuid;
        if (produit != null && !produit.isEmpty() && spnProduct != null)
            spnProduct.setText(produit, false);
        if (presetStr != null && !presetStr.isEmpty() && edtPreset != null)
            edtPreset.setText(presetStr);
        deliveryNotified = false;
        // Bypasser le dialog "Bon déjà complété" — FSM a déjà validé la livraison
        // Appeler startNewDeliveryC() qui lance la livraison sans le guard du dialog
        if (controller == null) return;
        try {
            new com.pa.lcr.lcp.storage.ActiveDeliveryStore(requireContext()).clear();
        } catch (Exception ignored) {}
        bypassDeliveryDialog = true;
        startNewDeliveryC();
    }

    private void startNewDeliveryC() {
        if (controller == null) return;
        // ✅ AJOUTÉ (8 sept 2026, demande Paul — "il se passe un temps
        // qu'on est incertain si oui ou non on a un deeplink en cours et
        // actif... avertir comment en cours par deeplink, vs new c") —
        // trouvé : New C et le deep link convergent tous deux vers
        // DeepLinkHandler.lancerLivraison() (via
        // lancerLivraisonDepuisTab()), mais armementEnCoursParCetteSession
        // n'était vérifié nulle part ici avant de foncer. Confirmé par un
        // vrai log : un clic New C suivi ~2s plus tard d'un deep link pour
        // le même WO ont armé en parallèle, sans se voir. Refuse
        // proprement maintenant, avec la vraie source.
        if (armementEnCoursParCetteSession) {
            String sourceEnCours = armementEnCoursSource != null ? armementEnCoursSource : "une autre livraison";
            String sourceAffichee = "DEEPLINK".equals(sourceEnCours) ? "deep link" : "New C";
            LogBus.api(node, "[ACTION-CLIC] NEW_C — refusé: armement déjà en cours (" + sourceAffichee + ")");
            if (ui != null) {
                final String msg = "Armement déjà en cours par " + sourceAffichee + " — patiente";
                ui.post(() -> android.widget.Toast.makeText(getContext(), msg, android.widget.Toast.LENGTH_SHORT).show());
            }
            return;
        }
        // ❌ RETIRÉ (4 sept 2026, demande Paul — "il peut arriver que le
        // livreur provoque une livraison sans wo. mais plus tard dans
        // fieldservice, la répartition va prendre le registre et #série
        // lcrnode timestamp on va le trouver dans dataverse et donc
        // l'appliquer à un wo spécifique") — ma correction précédente
        // bloquait ça à tort : une livraison sans WO connu au moment de
        // l'armement est un VRAI scénario métier légitime, pas une
        // erreur — la répartition la relie après coup via le registre/
        // lcrnode/timestamp dans Dataverse, pour ensuite facturer. Ce
        // qui compte vraiment : que cette livraison soit correctement
        // envoyée à Dataverse (même sans WO), pas de la bloquer.
        // ✅ AJOUTÉ (26 août 2026, demande Paul — "s'il arrive de deeplink
        // il applique son produit et valide aussi si le produit est bien
        // présent dans la liste de produit déjà scanné, si non il annule
        // la livraison") — vraie annulation, pas un défaut silencieux sur
        // "produit 1" quand le deep link attendait un produit précis
        // jamais trouvé parmi les produits scannés du registre.
        if (produitDeepLinkIntrouvableRaison != null) {
            LogBus.api(node, "[ACTION-CLIC] NEW_C — ANNULÉ: " + produitDeepLinkIntrouvableRaison);
            if (ui != null) {
                final String raisonUi = produitDeepLinkIntrouvableRaison;
                ui.post(() -> new android.app.AlertDialog.Builder(requireContext())
                        .setTitle("Livraison annulée")
                        .setMessage(raisonUi + "\n\nVérifie le produit chargé dans la citerne, ou contacte la répartition.")
                        .setPositiveButton("Compris", null)
                        .show());
            }
            return;
        }
        // ✅ AJOUTÉ (13 août 2026, demande Paul — "running_flowing doit
        // avoir l'approbation de toutes les sections") — garde commune,
        // peu importe si le démarrage vient du bouton C ou du deep link
        // (voir aussi lancerLivraisonDepuisTab dans MainActivity, même
        // vérification à ajouter côté deep link).
        if (!peutDemarrerLivraison()) {
            android.util.Log.w("InitSeq", "startNewDeliveryC: refusé — toutes les sections ne sont pas approuvées ("
                    + initSectionStatus.toString() + ")");
            if (ui != null) {
                ui.post(() -> android.widget.Toast.makeText(getContext(),
                        "Initialisation en cours — patiente un instant", android.widget.Toast.LENGTH_SHORT).show());
            }
            return;
        }
        refreshDelCodeFromTickSnapshotThrottled();
        int dc = lastDelCode;
        boolean tp = (dc & 0x0001) != 0;
        boolean flow = (dc & 0x0004) != 0;
        boolean act = (dc & 0x0008) != 0;
        if (tp || flow || act) {
            if (txtLive != null) txtLive.setText("LIVE: registre non prêt — faire Status (B) / Resolve (A)");
            LogBus.ui(node, ts("C bloqué: delCode=0x" + Integer.toHexString(dc)));
            updateButtons(controller.getState());
            return;
        }
        // ❌ RETIRÉ (4 sept 2026, demande Paul — "il ne devrait pas être là
        // tant que nous n'avons pas passé au travers des 7 inits et avoir
        // démarré une nouvelle livraison") — ce check se déclenchait AVANT
        // l'armement — à ce moment, aucune nouvelle livraison n'existe
        // encore pour ce WO, donc tout bit "preset atteint" lu ici ne peut
        // venir que d'un reste physique du registre appartenant à une
        // AUTRE livraison, pas pertinent pour un armement qui n'a pas
        // encore eu lieu. Même raison que le retrait côté deep link.
        // ❌ RETIRÉ DE NOUVEAU (14 sept 2026, demande Paul — "on a pas
        // besoin de le faire afficher deux fois... regarde dans le
        // code") — trouvé : le check "RECONSTRUIT (4 sept 2026)" qui
        // occupait cet endroit faisait exactement double emploi avec
        // celui reconstruit plus tard dans DeepLinkHandler.lancerLivraison()
        // (9 sept 2026, même logique exacte, même filtre getLatestForWo(woNum),
        // confirmé sans filtrage par source — s'applique autant à New C
        // qu'au deep link authentique, puisque startNewDeliveryCApresVerifPreset()
        // appelle lancerLivraisonDepuisTab() → lancerLivraison() juste
        // après). Résultat concret : le même résidu physique déclenchait
        // le MÊME dialogue "Preset déjà atteint" deux fois de suite pour
        // un seul clic New C — une fois ici, une fois dans lancerLivraison()
        // juste après avoir cliqué "Continuer" sur le premier. Retiré ici
        // — lancerLivraison() reste la seule source de vérité, pour New C
        // comme pour le deep link.
        startNewDeliveryCApresVerifPreset();
    }

    private void startNewDeliveryCApresVerifPreset() {
        if (!(getActivity() instanceof MainActivity)) return;
        MainActivity main = (MainActivity) getActivity();

        starting = true;
        startingSinceMs = System.currentTimeMillis();
        updateButtons(controller.getState());
        if (txtLive != null) txtLive.setText("LIVE: RUNNING_FLOWING (flow off - waiting progression)");

        int prod = getPendingProduct();
        String presetStr = edtPreset != null ? edtPreset.getText().toString() : "0";

        // ✅ Même principe que le deep link FieldService — woNum/woIdGuid déjà
        // connus du fragment (stables, jamais effacés), seul le ticket number
        // du registre change à chaque nouvelle livraison. Réutilise
        // lancerLivraison() de DeepLinkHandler: stabilisation BT, oneshot/start,
        // poll de fin, patchDataverse automatique — exactement le chemin testé
        // et fonctionnel du flux FSM normal.
        deliveryNotified = false; // reset pour la nouvelle livraison
        // ✅ Si ActiveDeliveryStore contient encore une livraison non terminée
        // (ex: ticket pending résolu via bouton B sans passer par doResolve)
        // → notifier + effacer avant de démarrer la nouvelle livraison
        try {
            com.pa.lcr.lcp.storage.ActiveDeliveryStore ads =
                new com.pa.lcr.lcp.storage.ActiveDeliveryStore(requireContext());
            com.pa.lcr.lcp.storage.ActiveDeliveryStore.ActiveDelivery active = ads.load();
            if (active != null && active.jobId != null && !active.jobId.isEmpty()) {
                ads.clear();
                // Notifier la livraison précédente comme terminée
                notifyDeliveryEndedToMainActivity();
            }
        } catch (Exception ignored) {}

        // ❌ RETIRÉ (4 sept 2026, demande Paul — "juste avant l'armement car
        // là on a un nouveau delivery-uid c'est clair ça non??") — ma
        // version "après armement" ici était redondante et au mauvais
        // endroit : startNewDeliveryCApresVerifPreset() appelle
        // lancerLivraisonDepuisTab() → DeepLinkHandler.lancerLivraison() —
        // le même chemin unifié que le deep link (confirmé plus tôt
        // aujourd'hui). Le vrai check "preset déjà atteint" est maintenant
        // dans lancerLivraison() lui-même (juste après le garde-fou
        // sale_number, juste avant l'armement) — il couvre donc déjà
        // automatiquement le bouton C, sans avoir besoin de sa propre
        // vérification séparée ici.
        String tk = (tabTransportKey != null) ? tabTransportKey.trim() : "";
        main.lancerLivraisonDepuisTab(tk, node, serialFromArgs,
            currentWoNum, currentWoIdGuid, String.valueOf(prod), presetStr, "");
    }

    private void doResolve() {
        if (controller == null) return;
        if (!verifierIoAvantAction("RESOLVE")) return;
        try { controller.alignOrRecover(); } catch (Exception e) { surErreurConnexion(e, "RESOLVE"); return; }
        ui.postDelayed(() -> {
            try {
                if (tabTransportKey != null)
                    MediaTransportManager.get(requireContext())
                        .activateExclusive(tabTransportKey, "TAB_A");
            } catch (Exception ignored) {}
            try { if (controller != null) controller.requestStatus(); } catch (Exception ignored) {}
            try { validateHeaderAsync(); } catch (Exception ignored) {}
            try { if (controller != null) controller.requestLiveSample(); } catch (Exception ignored) {}
            refreshDelCodeFromTickSnapshotThrottled();
            updateButtons(controller != null ? controller.getState() : null);

            // ✅ Après resolve ticket pending — notifier seulement si ActiveDeliveryStore
            // contient encore une livraison (= DeepLinkHandler n'a pas encore appelé onDeliveryEnded)
            // Si ActiveDeliveryStore est vide = DeepLinkHandler a déjà notifié → ne pas doubler
            ui.postDelayed(() -> {
                if (!isAdded() || getView() == null || controller == null) return;
                // ✅ CORRIGÉ (24 août 2026) — même bug, élargi pour accepter IDLE.
                com.pa.lcr.lcp.DeliveryState stCheck = controller.getState();
                if (stCheck != com.pa.lcr.lcp.DeliveryState.CONNECTED
                        && stCheck != com.pa.lcr.lcp.DeliveryState.IDLE) return;
                if (currentWoNum == null || currentWoNum.isEmpty()) return;
                try {
                    com.pa.lcr.lcp.storage.ActiveDeliveryStore ads =
                        new com.pa.lcr.lcp.storage.ActiveDeliveryStore(requireContext());
                    com.pa.lcr.lcp.storage.ActiveDeliveryStore.ActiveDelivery active = ads.load();
                    if (active != null && active.jobId != null && !active.jobId.isEmpty()) {
                        // ActiveDeliveryStore non vide = ticket pending non résolu par DeepLinkHandler
                        ads.clear();
                        notifyDeliveryEndedToMainActivity();
                    }
                    // Si ActiveDeliveryStore vide = DeepLinkHandler a déjà notifié → rien à faire
                } catch (Exception ignored) {}
            }, 1500);
        }, 900);
    }

    // ── Annuler livraison ─────────────────────────────────────────────────────────────
    private void annulerLivraison() {
        DeliveryController c = controller;
        if (c == null) return;
        if (!verifierIoAvantAction("ANNULER")) return;
        // ✅ AJOUTÉ (25 sept 2026, demande Paul — investigation d'une
        // vraie course confirmée par log réel : "terminée (preset
        // atteint), validée" se déclenchait quand même pour le job
        // qu'on vient d'annuler, poussé vers Dataverse en double par-
        // dessus la vraie annulation) — marque le job IMMÉDIATEMENT,
        // avant toute autre chose, pour fermer la fenêtre de course la
        // plus tôt possible. pollJobUntilDone() (DeepLinkHandler),
        // complètement séparé de ce Fragment, consultera ce même
        // drapeau avant de déclarer une fin normale.
        try {
            String jobIdPourAnnulation = c.getLastActiveJobId();
            if (jobIdPourAnnulation != null && !jobIdPourAnnulation.isEmpty()) {
                c.markJobCancelledByOperator(jobIdPourAnnulation);
            }
        } catch (Exception ignoredMarqueAnnul) {}
        if (btnAnnuler != null) {
            btnAnnuler.setEnabled(false);
            btnAnnuler.setText("⏳ Annulation en cours — veuillez patienter");
        }
        if (btnConnect  != null) btnConnect.setEnabled(false);
        if (btnA        != null) btnA.setEnabled(false);
        if (btnB        != null) btnB.setEnabled(false);
        if (btnC        != null) btnC.setEnabled(false);
        if (btnContinue != null) btnContinue.setEnabled(false);
        if (btnFinish   != null) btnFinish.setEnabled(false);
        if (btnRetourWO != null) btnRetourWO.setEnabled(false);
        double netAtCancelRaw   = parseDisplayNet();
        double grossAtCancelRaw = parseDisplayGross();

        // ✅ FIX (1/2) : utiliser la valeur CORRIGÉE (retour de gaz) si le
        // mécanisme de correction a accumulé quelque chose — sinon, retomber
        // sur la valeur brute affichée. Avant ce correctif, l'annulation
        // sauvegardait toujours la valeur brute, même quand la correction
        // retour-de-gaz avait des données plus fiables.
        double corrNet = 0.0, corrGross = 0.0;
        try { corrNet = c.getCumulativeCorrectedNetL(); } catch (Exception ignored) {}
        try { corrGross = c.getCumulativeCorrectedGrossL(); } catch (Exception ignored) {}
        final double netAtCancel   = (corrNet   != 0.0) ? corrNet   : netAtCancelRaw;
        final double grossAtCancel = (corrGross != 0.0) ? corrGross : grossAtCancelRaw;

        // ✅ FIX (2/2) : bloquer/confirmer si le NET reste négatif (retour de
        // gaz probable — pression du gun inférieure à celle du réservoir de
        // destination). Ne jamais sauvegarder silencieusement une annulation
        // avec NET négatif sans que le chauffeur en soit conscient.
        if (netAtCancel < 0) {
            if (btnAnnuler != null) {
                btnAnnuler.setEnabled(true);
                btnAnnuler.setText("⛔ Annuler la livraison");
            }
            if (btnConnect  != null) btnConnect.setEnabled(true);
            if (btnA        != null) btnA.setEnabled(true);
            if (btnB        != null) btnB.setEnabled(true);
            if (btnC        != null) btnC.setEnabled(true);
            if (btnContinue != null) btnContinue.setEnabled(true);
            if (btnFinish   != null) btnFinish.setEnabled(true);
            if (btnRetourWO != null) btnRetourWO.setEnabled(true);
            final double fNetAtCancel = netAtCancel;
            final double fGrossAtCancel = grossAtCancel;
            new androidx.appcompat.app.AlertDialog.Builder(requireContext())
                .setTitle("⚠️ NET négatif détecté")
                .setMessage("NET = " + String.format(Locale.ROOT, "%.2f", fNetAtCancel) + " L — probable retour de gaz "
                    + "(pression du gun inférieure à celle du réservoir de destination).\n\n"
                    + "Confirmer l'annulation quand même avec cette valeur ?")
                .setPositiveButton("Confirmer l'annulation", (d, w) ->
                    proceedWithAnnulation(c, fNetAtCancel, fGrossAtCancel))
                .setNegativeButton("Annuler (revenir en arrière)", null)
                .setCancelable(true)
                .show();
            return;
        }

        proceedWithAnnulation(c, netAtCancel, grossAtCancel);
    }

    // ✅ Extrait de la logique d'annulation existante — inchangée, juste
    // déplacée pour permettre le blocage/confirmation ci-dessus sur NET négatif.
    private void proceedWithAnnulation(DeliveryController c, double netAtCancel, double grossAtCancel) {
        if (btnAnnuler != null) {
            btnAnnuler.setEnabled(false);
            btnAnnuler.setText("⏳ Annulation en cours — veuillez patienter");
        }
        if (btnConnect  != null) btnConnect.setEnabled(false);
        if (btnA        != null) btnA.setEnabled(false);
        if (btnB        != null) btnB.setEnabled(false);
        if (btnC        != null) btnC.setEnabled(false);
        if (btnContinue != null) btnContinue.setEnabled(false);
        if (btnFinish   != null) btnFinish.setEnabled(false);
        if (btnRetourWO != null) btnRetourWO.setEnabled(false);
        // ✅ Poser le flag AVANT bg.execute — évite race avec onStateChanged(ENDED)
        cancelInProgress = true;
        derniereAnnulationOperateurMs = System.currentTimeMillis();
        // ✅ AJOUTÉ (13 oct 2026, demande Paul — annulation = mêmes informations
        // qu'une livraison complète) — job_id capturé AVANT forceEndSync(), qui
        // peut réinitialiser le job courant du contrôleur.
        String jobIdAnnulTmp = "";
        try { String j0 = c.getLastActiveJobId(); if (j0 != null) jobIdAnnulTmp = j0.trim(); } catch (Exception ignoredJobAnnul) {}
        final String jobIdAnnul = jobIdAnnulTmp;
        safeBg(() -> {
            try {
                // 1. Terminer la livraison ET confirmer via lecture réelle du registre
                // (deliveryActive == false) — évite état transitoire au redémarrage
                boolean confirmed = false;
                try { confirmed = c.forceEndSync(8000); } catch (Exception ignored) {}
                android.util.Log.i("Annuler", "forceEndSync confirmed=" + confirmed);

                // 3. Resolve synchrone — consomme le ticket pending → CONNECTED propre
                // api_deliveryAlignA() est synchrone contrairement à alignOrRecover()
                try { c.api_deliveryAlignA(); } catch (Exception ignored) {}
                // ✅ Reset lastDelCode — évite btnC grisé à cause de bits stale
                lastDelCode = 0;

                // 4. Attendre CONNECTED propre (max 5s)
                for (int i = 0; i < 25; i++) {
                    try { Thread.sleep(200); } catch (Exception ignored) {}
                    // ✅ CORRIGÉ (24 août 2026) — même bug, élargi pour accepter IDLE.
                    com.pa.lcr.lcp.DeliveryState stWait = c.getState();
                    if (stWait == com.pa.lcr.lcp.DeliveryState.CONNECTED
                            || stWait == com.pa.lcr.lcp.DeliveryState.IDLE) break;
                }
                // Reconnecter le transport si nécessaire
                try {
                    if (tabTransportKey != null)
                        com.pa.lcr.lcp.transport.MediaTransportManager.get(requireContext())
                            .activateExclusive(tabTransportKey, "ANNULATION_DONE");
                } catch (Exception ignored) {}
                // Rafraîchir l'état UI → CONNECTED Ready
                try { c.requestStatus(); } catch (Exception ignored) {}

                // ✅ AJOUTÉ (9 sept 2026, demande Paul — "un genre de
                // validation de lecture après une annulation d'une
                // livraison, comme si on faisait un reset du tab, sans
                // démarrer une nouvelle livraison") — trouvé, avec Paul :
                // la boucle ci-dessus ne vérifiait que l'état général
                // (CONNECTED/IDLE) — jamais les vrais bits delCode (preset
                // atteint, 0x0080/0x0040). L'annulation utilise
                // forceEndSync() (CMD_END forcé), un chemin différent
                // d'une vraie fin par preset atteint naturellement — le
                // tab se déclarait "propre" dès que l'état général
                // revenait, sans jamais confirmer que le registre avait
                // vraiment fini de nettoyer son résidu. Vraie validation
                // de lecture ici, pas un armement : relit delCode, réessaie
                // avec une vraie relecture forcée (requestStatus()) entre
                // chaque, jusqu'à 5s — trace clairement dans Support si le
                // résidu persiste au-delà, sans jamais bloquer le retour à
                // l'écran normal (best-effort, comme le reste de
                // l'annulation).
                int dcApresAnnulation = c.getLastDelCode();
                boolean presetResiduelApresAnnulation =
                    (dcApresAnnulation & com.pa.lcr.lcp.LcpLink.DC_NET_PRESET_REACHED) != 0
                    || (dcApresAnnulation & com.pa.lcr.lcp.LcpLink.DC_GROSS_PRESET_REACHED) != 0;
                int tentativesValidationAnnulation = 0;
                while (presetResiduelApresAnnulation && tentativesValidationAnnulation < 10) {
                    tentativesValidationAnnulation++;
                    LogBus.api(node, "[ANNULATION-VALIDATION] résidu preset encore présent après annulation (delCode=0x"
                        + Integer.toHexString(dcApresAnnulation) + "), réessai " + tentativesValidationAnnulation + "/10");
                    try {
                        c.requestStatus();
                        Thread.sleep(500);
                    } catch (Exception ignoredValidationAnnulation) {}
                    dcApresAnnulation = c.getLastDelCode();
                    presetResiduelApresAnnulation =
                        (dcApresAnnulation & com.pa.lcr.lcp.LcpLink.DC_NET_PRESET_REACHED) != 0
                        || (dcApresAnnulation & com.pa.lcr.lcp.LcpLink.DC_GROSS_PRESET_REACHED) != 0;
                }
                if (presetResiduelApresAnnulation) {
                    LogBus.api(node, "[ANNULATION-VALIDATION] résidu preset toujours présent après 5s (delCode=0x"
                        + Integer.toHexString(dcApresAnnulation) + ") — le prochain armement (deep link ou New C) le détectera et redemandera");
                } else if (tentativesValidationAnnulation > 0) {
                    LogBus.api(node, "[ANNULATION-VALIDATION] registre confirmé propre après "
                        + tentativesValidationAnnulation + " réessai(s) — aucun résidu, aucune nouvelle livraison démarrée");
                }

                // ✅ AJOUTÉ (17 nov 2026, demande Paul — « si je suis encore à pending / ce que tu vois sur status,
                // il faut faire Resolve A ») — constaté : après une annulation, le registre peut rester à
                // END_DELIVERY (ds=0x0400, bit 0x80 absent = ticket encore en attente) ; Resolve (A) le libère.
                // Resolve (A) = alignement sans impression, sans armement ; jamais pendant un débit.
                try {
                    for (int essaiA = 1; essaiA <= 3; essaiA++) {
                        try { c.requestStatus(); Thread.sleep(600); } catch (Exception ignoredRq) {}
                        com.pa.lcr.lcp.DeliveryState stA = c.getState();
                        if (stA == com.pa.lcr.lcp.DeliveryState.RUNNING_FLOWING || stA == com.pa.lcr.lcp.DeliveryState.RUNNING_PAUSED) break;
                        int dsA = c.getLastDelStatus();
                        boolean encorePending = (dsA & 0x0400) != 0 && (dsA & 0x0080) == 0;
                        if (!encorePending) {
                            if (essaiA > 1) LogBus.api(node, "[ANNULATION-RESOLVE-A] registre revenu au repos (ds=0x" + Integer.toHexString(dsA) + ") après " + (essaiA - 1) + " Resolve (A)");
                            break;
                        }
                        LogBus.api(node, "[ANNULATION-RESOLVE-A] ticket encore en attente après annulation (ds=0x" + Integer.toHexString(dsA)
                            + ", dc=0x" + Integer.toHexString(c.getLastDelCode()) + ") — Resolve (A) automatique " + essaiA + "/3");
                        try { c.api_deliveryAlignA(); } catch (Exception ignoredAl) {}
                        try { Thread.sleep(800); } catch (Exception ignoredSl) {}
                    }
                } catch (Exception eResA) {
                    LogBus.api(node, "[ANNULATION-RESOLVE-A] ERR (non-bloquant): " + eResA.getMessage());
                }

                // 4. Lire le ticket UID généré par endDelivery
                String ticketNo = "";
                try {
                    com.pa.lcr.lcp.ApiResult snap = c.api_tickSnapshot();
                    if (snap != null && snap.data != null) {
                        ticketNo = snap.data.optString("ticket_no", "");
                        org.json.JSONObject result = snap.data.optJSONObject("result");
                        if (result != null && ticketNo.isEmpty())
                            ticketNo = result.optString("ticket_no", "");
                    }
                } catch (Exception e) {
                    android.util.Log.w("DIAG-TICKET", "api_tickSnapshot() EXCEPTION: " + e.getMessage());
                }
                android.util.Log.i("DIAG-TICKET", "après api_tickSnapshot(): ticketNo=\"" + ticketNo + "\"");
                // ✅ AJOUTÉ (28 août 2026, demande Paul — "voyons la
                // question d'une ticket annulé") — trouvé : api_tickSnapshot()
                // reste vide ici car forceEndSync() (CMD_END forcé, pas le
                // flux de complétion normal) ne remplit jamais job.ticketNo.
                // Repli sur lastKnownTicketNo — déjà suivi fidèlement via
                // onTicketInfo(), confirmé correct dans ce même log
                // ("120") jusqu'au moment même de l'annulation.
                if (ticketNo.isEmpty() && lastKnownTicketNo != null && !lastKnownTicketNo.isEmpty()) {
                    ticketNo = lastKnownTicketNo;
                }
                android.util.Log.i("DIAG-TICKET", "après repli lastKnownTicketNo (\"" + lastKnownTicketNo + "\"): ticketNo=\"" + ticketNo + "\"");
                // ✅ AJOUTÉ (28 août 2026, demande Paul — "il devrait quand
                // même retrouver le nom du fichier comme les autres tout
                // est là pour l'avoir") — troisième repli : si
                // lastKnownTicketNo n'a JAMAIS été rempli (annulation très
                // tôt, avant le premier onTicketInfo()), lecture FRAÎCHE
                // et directe du registre — le même repli sale_number déjà
                // intégré dans readTicketNo23() s'applique ici aussi, pas
                // besoin de le réinventer.
                // ✅ AJOUTÉ (28 août 2026, demande Paul — "je te le dis
                // arrête c'est une nouvelle annulation" — le repli
                // précédent ne suffisait pas malgré readTicketNo23()
                // confirmée fonctionnelle quelques centaines de ms avant
                // ET après cette même séquence) — log précis ici pour
                // capturer ce qui se passe VRAIMENT à ce point exact —
                // succès, exception, ou genuinement vide.
                if (ticketNo.isEmpty() && c != null) {
                    android.util.Log.i("DIAG-TICKET", "AVANT api_readTicketNo23Frais()");
                    String fraisTicket = c.api_readTicketNo23Frais();
                    android.util.Log.i("DIAG-TICKET", "APRÈS api_readTicketNo23Frais() = \"" + fraisTicket + "\"");
                    if (fraisTicket != null && !fraisTicket.isEmpty()) {
                        ticketNo = fraisTicket;
                    }
                }
                android.util.Log.i("DIAG-TICKET", "valeur FINALE de ticketNo=\"" + ticketNo + "\"");

                // 5. Contexte WO — priorité à currentWoNum/currentWoIdGuid
                // (champs du fragment, protégés aujourd'hui contre
                // l'écrasement par une valeur vide — voir lookupWoForTicket()
                // plus tôt), ActiveDeliveryStore seulement en repli si ces
                // champs sont vides. Avant ce correctif, cette section
                // ignorait complètement currentWoIdGuid, se fiant
                // uniquement à ActiveDeliveryStore — une source séparée,
                // pas nécessairement à jour pour ce chemin précis.
                String woNum = (currentWoNum != null && !currentWoNum.isEmpty()) ? currentWoNum : "";
                String woIdGuid = (currentWoIdGuid != null && !currentWoIdGuid.isEmpty()) ? currentWoIdGuid : "";
                try {
                    if (woNum.isEmpty() || woIdGuid.isEmpty()) {
                        com.pa.lcr.lcp.storage.ActiveDeliveryStore ads =
                            new com.pa.lcr.lcp.storage.ActiveDeliveryStore(requireContext());
                        com.pa.lcr.lcp.storage.ActiveDeliveryStore.ActiveDelivery ad = ads.load();
                        if (ad != null) {
                            if (woNum.isEmpty() && ad.woNum != null) woNum = ad.woNum;
                            if (woIdGuid.isEmpty() && ad.woIdGuid != null) woIdGuid = ad.woIdGuid;
                        }
                    }
                } catch (Exception ignored) {}

                // ✅ AJOUTÉ (13 oct 2026, demande Paul — "ce n'est pas le 308
                // car il était là avant") — trouvé avec les fichiers réels : les
                // replis ci-dessus (tickSnapshot / lastKnownTicketNo) ont rendu 308,
                // le ticket de la livraison PRÉCÉDENTE (déjà terminée et synchronisée),
                // alors que l'armement de CETTE livraison avait enregistré 309. Le
                // ticket de la ligne d'armement (ancre par job_id) fait foi pour
                // l'annulation de ce job; les replis restent pour le cas sans ligne.
                if (!jobIdAnnul.isEmpty()) {
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbTicketArm = null;
                    try {
                        dbTicketArm = new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow rowTicketArm =
                            dbTicketArm.getByJobId(jobIdAnnul);
                        if (rowTicketArm != null && rowTicketArm.ticketNo != null
                                && !rowTicketArm.ticketNo.trim().isEmpty()
                                && !rowTicketArm.ticketNo.trim().equals(ticketNo)) {
                            android.util.Log.w("Annuler", "ticket de l'annulation corrigé: \"" + ticketNo
                                + "\" (repli registre/tick) → \"" + rowTicketArm.ticketNo.trim() + "\" (ligne d'armement job_id=" + jobIdAnnul + ")");
                            ticketNo = rowTicketArm.ticketNo.trim();
                        }
                    } catch (Exception eTicketArm) {
                        android.util.Log.w("Annuler", "Lecture ticket armement ERR (non-bloquant): " + eTicketArm.getMessage());
                    } finally {
                        if (dbTicketArm != null) { try { dbTicketArm.close(); } catch (Exception ignored) {} }
                    }
                }

                // 6. Logger TYPE_ANNULATION dans SQLite avec le ticket UID
                try {
                    // ✅ CORRIGÉ (28 août 2026, demande Paul — "sur une bd
                    // vierge... il me faut toutes les mêmes informations
                    // qu'une livraison dans le json et dataverse mais avec
                    // le statut annulé avec le net à 0 et le gross à 0") —
                    // trois trous trouvés en retraçant : (1) serial_id/
                    // lcrnode/btmac jamais inclus dans cette insertion —
                    // même bug que celui corrigé plus tôt aujourd'hui pour
                    // onDeliveryEnded(), mais ce chemin d'annulation ne
                    // l'avait jamais reçu; (2) net_l/gross_l utilisaient
                    // les valeurs RÉELLES au moment de l'annulation (ex:
                    // 2L), pas 0/0 comme demandé — gardées dans le JSON
                    // pour diagnostic, mais les colonnes structurées
                    // (celles poussées vers Dataverse) sont maintenant
                    // forcées à 0; (3) aucun backup JSON local n'était
                    // jamais écrit pour une annulation — seul le chemin
                    // "retour au bon de travail" (livraison normale)
                    // l'avait. Sur une BD vierge (réinstall), c'était donc
                    // la SEULE trace possible d'une annulation qui
                    // manquait complètement.
                    // ✅ CORRIGÉ (28 août 2026) — gardait le MAC SANS
                    // préfixe "BT:" (substring(3) le retirait), alors que
                    // les livraisons normales le conservent dans Dataverse
                    // (confirmé: "BT:00:01:95:87:72:A1"). Garde maintenant
                    // le format complet, cohérent avec le reste.
                    String macAnnul = (tabTransportKey != null) ? tabTransportKey.trim() : "";
                    int produitAnnul = getPendingProduct();
                    double presetAnnul = 0;
                    try {
                        if (edtPreset != null) {
                            String presetTxtAnnul = edtPreset.getText().toString().trim();
                            if (!presetTxtAnnul.isEmpty()) presetAnnul = Double.parseDouble(presetTxtAnnul);
                        }
                    } catch (Exception ignored) {}
                    String descAnnul = "";
                    String codeAnnul = "";
                    int typeProduitAnnul = -1;
                    try {
                        com.pa.lcr.lcp.storage.RegisterProductStore prodStoreAnnul =
                            new com.pa.lcr.lcp.storage.RegisterProductStore(requireContext());
                        java.util.List<com.pa.lcr.lcp.storage.RegisterProductStore.Row> lignesAnnul =
                            prodStoreAnnul.getAll(serialFromArgs, node);
                        if (lignesAnnul.isEmpty()) lignesAnnul = prodStoreAnnul.getAll(serialFromArgs);
                        for (com.pa.lcr.lcp.storage.RegisterProductStore.Row ligneAnnul : lignesAnnul) {
                            if (ligneAnnul.noteIdx == produitAnnul) {
                                descAnnul = ligneAnnul.description;
                                codeAnnul = ligneAnnul.productCode;
                                typeProduitAnnul = ligneAnnul.productType;
                                break;
                            }
                        }
                    } catch (Exception e) {
                        android.util.Log.w("Annuler", "Recherche produit (annulation) ERR (non-bloquant): " + e.getMessage());
                    }
                    // ✅ REFACTORISÉ (28 août 2026, demande Paul — "analyse
                    // tout ce qui est nécessaire") — le payload interne
                    // (cancel_reason/net_at_cancel/etc.) est construit
                    // D'ABORD, puis utilisé comme base pour la fonction
                    // partagée — même patron que partout ailleurs
                    // aujourd'hui.
                    // ✅ AJOUTÉ (13 oct 2026, demande Paul — "il faut la même
                    // information que la livraison complète") — base = payload de
                    // la ligne d'armement (RUNNING_FLOWING) retrouvée par job_id
                    // (lecture BD seulement, aucun appel au registre), puis
                    // complété avec delivery_uid / ticket_no / sale_no. Repli sur
                    // le payload minimal d'avant si aucune ligne n'est trouvée.
                    org.json.JSONObject payload = new org.json.JSONObject();
                    // stopid/productid (GUID Field Service): valeurs du tab, avec repli
                    // sur celles de la ligne d'armement si le tab les a perdues.
                    String stopIdAnnul = getCurrentStopId();
                    String productIdAnnul = getCurrentProductId();
                    if (!jobIdAnnul.isEmpty()) {
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbArmAnnul = null;
                        try {
                            dbArmAnnul = new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow rowArmAnnul =
                                dbArmAnnul.getByJobId(jobIdAnnul);
                            if (rowArmAnnul != null && rowArmAnnul.payloadJson != null
                                    && !rowArmAnnul.payloadJson.trim().isEmpty()) {
                                payload = new org.json.JSONObject(rowArmAnnul.payloadJson);
                            }
                            if (rowArmAnnul != null) {
                                if ((stopIdAnnul == null || stopIdAnnul.isEmpty()) && rowArmAnnul.stopid != null)
                                    stopIdAnnul = rowArmAnnul.stopid;
                                if ((productIdAnnul == null || productIdAnnul.isEmpty()) && rowArmAnnul.productid != null)
                                    productIdAnnul = rowArmAnnul.productid;
                            }
                            if (rowArmAnnul == null || rowArmAnnul.payloadJson == null
                                    || rowArmAnnul.payloadJson.trim().isEmpty()) {
                                android.util.Log.w("Annuler", "Aucune ligne d'armement pour job_id=" + jobIdAnnul + " — payload minimal");
                            }
                        } catch (Exception eArmAnnul) {
                            payload = new org.json.JSONObject();
                            android.util.Log.w("Annuler", "Lecture armement (annulation) ERR (non-bloquant): " + eArmAnnul.getMessage());
                        } finally {
                            if (dbArmAnnul != null) { try { dbArmAnnul.close(); } catch (Exception ignored) {} }
                        }
                        payload.put("job_id", jobIdAnnul);
                    } else {
                        android.util.Log.w("Annuler", "job_id introuvable pour l'annulation — payload minimal, job_id non écrit");
                    }
                    payload.put("status",          "CANCELLED");
                    if (!woNum.isEmpty() && !ticketNo.isEmpty()) {
                        payload.put("delivery_uid", woNum + "-" + ticketNo);
                    } else {
                        android.util.Log.w("Annuler", "delivery_uid non généré (wo=\"" + woNum + "\" ticket=\"" + ticketNo + "\")");
                    }
                    if (!ticketNo.isEmpty()) {
                        payload.put("ticket_no", ticketNo);
                        payload.put("sale_no",   ticketNo);
                    }
                    payload.put("cancelled",       true);
                    payload.put("cancel_reason",   "operator_cancel");
                    payload.put("net_at_cancel",   netAtCancel);
                    payload.put("gross_at_cancel", grossAtCancel);
                    payload.put("cancel_ts",       System.currentTimeMillis());
                    android.content.ContentValues cv =
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.construireLivraisonComplete(
                            jobIdAnnul, woNum, woIdGuid, ticketNo, ticketNo,
                            0.0, 0.0, serialFromArgs, node, macAnnul,
                            produitAnnul, descAnnul, codeAnnul, typeProduitAnnul, presetAnnul,
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_ANNULATION,
                            "ANNULATION",
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING,
                            payload.toString(), stopIdAnnul, productIdAnnul);
                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SOURCE, "OPERATEUR");
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbAnnuler =
                        new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                    try {
                        // ✅ CORRIGÉ (13 oct 2026, demande Paul — "juste un fichier") —
                        // avec un job_id connu, la ligne d'armement de CE job devient
                        // l'annulation (même patron que l'armement et la fin de livraison)
                        // au lieu d'une 2e ligne: sinon l'armement restait PENDING et
                        // partait à Dataverse comme livraison fantôme (vide, ORIGINAL).
                        if (!jobIdAnnul.isEmpty()) {
                            dbAnnuler.upsertByJobId(cv);
                        } else {
                            long idIns = dbAnnuler.insertDelivery(cv);
                            // ✅ AJOUTÉ (17 nov 2026, logs Paul) — livraison récupérée (job_id inconnu du contrôleur) : la ligne
                            // filet de sécurité (même wo+ticket) refusait l'annulation (UNIQUE) → l'annulation n'était jamais
                            // enregistrée et le bouton « Retour au bon de travail » ne revenait pas. On convertit cette ligne.
                            if (idIns <= 0) {
                                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow dup = dbAnnuler.getByWoAndTicket(woNum, ticketNo);
                                if (dup != null && !"ANNULATION".equalsIgnoreCase(dup.type)) {
                                    if (dup.jobId != null && !dup.jobId.trim().isEmpty())
                                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_JOB_ID, dup.jobId);
                                    cv.remove(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TS_CREATED_MS);
                                    int nUp = dbAnnuler.updateDelivery(dup.id, cv);
                                    LogBus.api(node, "[ANNULATION] ligne existante id=" + dup.id + " (" + dup.type + ") convertie en ANNULATION — maj=" + nUp);
                                }
                            }
                        }
                    } finally {
                        try { dbAnnuler.close(); } catch (Exception ignored) {}
                    }
                    android.util.Log.i("Annuler", "Annulation loggée wo=" + woNum + " ticket=" + ticketNo);

                    // ✅ AJOUTÉ (28 août 2026, demande Paul — "je te
                    // confirme que le ticket 122 est dans dataverse [...]
                    // l'annulation a été fait sur le 122 avant d'effacer
                    // la bd" — confirmé absent de Dataverse) — trouvé :
                    // ce chemin (annulation) écrit sync_status=PENDING,
                    // mais rien ne déclenchait syncAll() immédiatement
                    // après — exactement le même trou déjà corrigé plus
                    // tôt aujourd'hui pour onDeliveryEnded() (livraison
                    // normale), mais jamais répliqué ici. Sans ce
                    // déclenchement, une annulation suivie d'un réinstall
                    // rapide (avant le cycle périodique de 15 min) perdait
                    // la synchronisation pour de bon — exactement le
                    // scénario réel que Paul vient de vivre. Même patron
                    // exact que celui de DeepLinkHandler.onDeliveryEnded().
                    // ✅ CORRIGÉ (build cassé — "must be final or
                    // effectively final") — woNum/woIdGuid sont réassignés
                    // plus haut (repli ActiveDeliveryStore), donc pas
                    // effectively final — copies finales nécessaires pour
                    // la capture dans les lambdas imbriquées ci-dessous.
                    final String fWoNumForPatch = woNum;
                    final String fWoIdGuidForPatch = woIdGuid;
                    try {
                        com.pa.lcrdemo.auth.MsalTokenProvider tpAnnul =
                            new com.pa.lcrdemo.auth.MsalTokenProvider(requireContext());
                        tpAnnul.init(new com.pa.lcrdemo.auth.MsalTokenProvider.InitCallback() {
                            @Override public void onReady() {
                                tpAnnul.acquireTokenSilentFromWorker(
                                    new com.pa.lcrdemo.auth.MsalTokenProvider.TokenCallback() {
                                    @Override public void onSuccess(String token) {
                                        new Thread(() -> {
                                            try {
                                                com.pa.lcrdemo.dataverse.LcrDeliverySync.syncAll(requireContext(), token);
                                            } catch (Exception e) {
                                                android.util.Log.w("Annuler", "syncAll post-annulation ERR: " + e.getMessage());
                                            }
                                            // ✅ CORRIGÉ (28 août 2026,
                                            // demande Paul — "le plus
                                            // robuste, patchSummaryConsolidated,
                                            // se déclenche automatiquement
                                            // à la fin") — remplace l'appel
                                            // à patchDataverse() (plus
                                            // simple) par le même
                                            // mécanisme consolidé
                                            // (fusion+ETag) que la
                                            // livraison normale et le
                                            // bouton bleu — un seul et
                                            // même système partout, pas
                                            // deux. Réutilise le token
                                            // déjà acquis ci-dessus.
                                            try {
                                                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb lcrFinal =
                                                    new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                                                java.util.List<com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow> allRows;
                                                try {
                                                    allRows = lcrFinal.getAllForWo(fWoNumForPatch);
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
                                                        token, patchGuid, fWoNumForPatch, livraisons);
                                                    android.util.Log.i("Annuler", "patchSummaryConsolidated post-annulation OK — "
                                                        + livraisons.length() + " livraison(s), wo=" + fWoNumForPatch);
                                                }
                                            } catch (Exception e) {
                                                android.util.Log.w("Annuler", "patchSummaryConsolidated post-annulation ERR (probablement hors ligne) — "
                                                    + "mise en file pour retry automatique: " + e.getMessage());
                                                // ✅ AJOUTÉ (8 sept 2026, demande Paul) — ce
                                                // chemin (patch après une annulation) était
                                                // marqué "(non-bloquant)" — l'échec était
                                                // juste logué, rien n'était mis en file. Même
                                                // mécanisme exact que le bouton bleu et la fin
                                                // de livraison automatique.
                                                try {
                                                    org.json.JSONObject queuePayloadAnnuler = new org.json.JSONObject();
                                                    queuePayloadAnnuler.put("consolidated", true);
                                                    queuePayloadAnnuler.put("workOrderId", currentWoIdGuid != null ? currentWoIdGuid : "");
                                                    queuePayloadAnnuler.put("woNum", fWoNumForPatch != null ? fWoNumForPatch : "");
                                                    String queueUidAnnuler = (fWoNumForPatch != null ? fWoNumForPatch : "wo")
                                                        + "-consolidated-" + System.currentTimeMillis();
                                                    queuePayloadAnnuler.put("deliveryUid", queueUidAnnuler);
                                                    com.pa.lcrdemo.dataverse.DeliveryResultQueueDb queueDbAnnuler =
                                                        new com.pa.lcrdemo.dataverse.DeliveryResultQueueDb(requireContext());
                                                    try {
                                                        queueDbAnnuler.upsertPending(queueUidAnnuler, queuePayloadAnnuler.toString());
                                                    } finally {
                                                        try { queueDbAnnuler.close(); } catch (Exception ignored) {}
                                                    }
                                                    com.pa.lcrdemo.dataverse.DeliverySyncScheduler.triggerNow(requireContext());
                                                    android.util.Log.i("Annuler", "patchSummaryConsolidated post-annulation — mise en file OK, retry dès réseau dispo");
                                                } catch (Exception eQueueAnnuler) {
                                                    android.util.Log.w("Annuler", "patchSummaryConsolidated post-annulation — mise en file ERR: " + eQueueAnnuler.getMessage());
                                                }
                                            }
                                        }).start();
                                    }
                                    @Override public void onError(Exception e) {
                                        android.util.Log.w("Annuler", "syncAll post-annulation — token ERR: " + e.getMessage());
                                    }
                                });
                            }
                            @Override public void onError(Exception e) {
                                android.util.Log.w("Annuler", "syncAll post-annulation — MSAL init ERR: " + e.getMessage());
                            }
                        });
                    } catch (Exception e) {
                        android.util.Log.w("Annuler", "syncAll post-annulation — déclenchement ERR: " + e.getMessage());
                    }

                    // ✅ AJOUTÉ (28 août 2026) — backup JSON local, même
                    // structure exacte que celle déjà utilisée pour une
                    // livraison normale (retournerAuWorkOrder) — seule
                    // trace possible sur une BD vierge après réinstall.
                    // net_l/gross_l à 0 ici aussi, cohérent avec la BD.
                    try {
                        org.json.JSONObject backupPayloadAnnul =
                            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.construireJsonLivraisonComplet(
                                jobIdAnnul, woNum, woIdGuid, ticketNo, ticketNo,
                                0.0, 0.0, serialFromArgs, node, macAnnul,
                                produitAnnul, descAnnul, codeAnnul, typeProduitAnnul, presetAnnul,
                                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_ANNULATION,
                                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING,
                                payload.toString(), stopIdAnnul, productIdAnnul);
                        com.pa.lcr.lcp.storage.LocalDeliveryBackup.backupDeliveryAsync(
                            requireContext().getApplicationContext(), woNum, ticketNo, backupPayloadAnnul);
                    } catch (Exception e) {
                        android.util.Log.w("Annuler", "Backup local ERR (non-bloquant): " + e.getMessage());
                    }
                } catch (Exception e) {
                    android.util.Log.w("Annuler", "Insert ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(node, "RegisterTabFragment.Insert", e); } catch (Exception ignored) {}
                }

                // 7. Marquer CANCELLED dans ActiveDeliveryStore — garder le contexte WO
                // pour que retournerAuWorkOrder() ait encore le woNum/woIdGuid
                // si le chauffeur relance avec bouton C sans repasser par FSM
                try {
                    com.pa.lcr.lcp.storage.ActiveDeliveryStore ads2 =
                        new com.pa.lcr.lcp.storage.ActiveDeliveryStore(requireContext());
                    com.pa.lcr.lcp.storage.ActiveDeliveryStore.ActiveDelivery ad2 = ads2.load();
                    if (ad2 != null) {
                        ads2.save(ad2.woNum, ad2.woIdGuid, ad2.jobId,
                            ad2.mac, ad2.node, ad2.serialId,
                            ad2.produit, ad2.preset, "CANCELLED");
                    }
                } catch (Exception ignored) {}

                // 8. Rester dans l'APK — remettre l'UI à zéro
                cancelInProgress = false;

                // ✅ Boucle de confirmation — réessaie jusqu'à ce que le bit ticket
                // pending soit vraiment retombé (max 5s), au lieu d'un délai fixe
                // qui pouvait être insuffisant et laisser btnC grisé à tort
                try {
                    DeliveryController cRefresh = controller;
                    if (cRefresh != null) {
                        for (int i = 0; i < 17; i++) {
                            try { Thread.sleep(300); } catch (Exception ignored) {}
                            com.pa.lcr.lcp.ApiResult snapRefresh = cRefresh.api_tickSnapshot();
                            if (snapRefresh != null && snapRefresh.data != null) {
                                int dcRefresh = snapRefresh.data.optInt("delCode", lastDelCode);
                                lastDelCode = dcRefresh;
                                boolean tpStill = (dcRefresh & 0x0001) != 0;
                                if (!tpStill) break;
                            }
                        }
                    }
                } catch (Exception ignored) {}

                final String ticketNoPourAffichage = ticketNo != null ? ticketNo : "";
                final String woNumPourAffichage = woNum != null ? woNum : "";
                // ✅ AJOUTÉ (25 sept 2026, demande Paul — "il faut
                // rafraîchir tout le tab avec les dernières infos. le
                // ticket_number(sales_number) puisqu'il s'est rendu au
                // flowing s'est incrémenté") — trouvé : l'écran
                // n'affichait que le ticket ANNULÉ lui-même, jamais une
                // vraie relecture fraîche — alors que #22 (SaleNumber)
                // s'incrémente déjà AU DÉBUT de la livraison (confirmé
                // par la doc officielle), donc même annulée, le registre
                // est déjà rendu au numéro suivant. Lecture fraîche ici
                // (même mécanisme que api_readTicketNo23Frais() ailleurs,
                // avec repli sale_number déjà intégré) — ce que l'écran
                // montre après une annulation doit refléter l'état RÉEL
                // du registre maintenant, pas l'ancien ticket qu'on vient
                // d'annuler.
                try { if (c != null) c.api_readTicketNo23Frais(); } catch (Exception ignoredFraisAnnul) {}
                ui.post(() -> {
                    if (txtQtyNet   != null) txtQtyNet.setText("NET: 0.0");
                    if (txtQtyGross != null) txtQtyGross.setText("GROSS: 0.0");
                    // ✅ CORRIGÉ (9 sept 2026, demande Paul — "même si c'est
                    // annulé j'ai besoin de retrouver dans la partie
                    // ticket le delivery-uid, quand je fais annulé il
                    // n'affiche pas") — trouvé : cette fonction retrouve
                    // déjà correctement le vrai ticketNo (trois replis) et
                    // l'écrit correctement en BD/JSON (TYPE_ANNULATION,
                    // confirmé) — mais écrasait ensuite systématiquement
                    // l'écran avec "—", jetant tout ce travail de
                    // résolution. Affiche maintenant le vrai ticket/UID
                    // retrouvé — jamais perdu en BD/JSON, juste jamais
                    // montré à l'écran jusqu'ici.
                    if (txtTicketNo != null) {
                        txtTicketNo.setText("Ticket Number : " + (ticketNoPourAffichage.isEmpty() ? "—" : ticketNoPourAffichage));
                    }
                    if (txtDeliveryUid != null) {
                        String uidPourAffichage = (!woNumPourAffichage.isEmpty() && !ticketNoPourAffichage.isEmpty())
                            ? woNumPourAffichage + "-" + ticketNoPourAffichage
                            : ticketNoPourAffichage;
                        txtDeliveryUid.setText("Delivery UID : " + (uidPourAffichage.isEmpty() ? "—" : uidPourAffichage));
                    }
                    // ✅ AJOUTÉ (25 sept 2026) — réutilise la fonction déjà
                    // existante et déjà testée (27 août) pour afficher le
                    // vrai Sale Number courant du registre, avec son
                    // soulignement habituel — jamais appelée sur ce
                    // chemin d'annulation jusqu'ici.
                    afficherTicketEtSaleNumberAvecSoulignement(ticketNoPourAffichage);
                    // ✅ Réactiver tous les boutons désactivés pendant l'annulation
                    if (btnAnnuler  != null) btnAnnuler.setEnabled(true);
                    if (btnConnect  != null) btnConnect.setEnabled(true);
                    if (btnA        != null) btnA.setEnabled(true);
                    if (btnB        != null) btnB.setEnabled(true);
                    if (btnC        != null) btnC.setEnabled(true);
                    if (btnContinue != null) btnContinue.setEnabled(true);
                    if (btnFinish   != null) btnFinish.setEnabled(true);
                    if (btnRetourWO != null) btnRetourWO.setEnabled(true);
                    updateButtons(controller != null ? controller.getState() : null);
                    // ✅ AJOUTÉ (25 sept 2026, demande Paul) — rafraîchit
                    // aussi le panneau "WO complété" (Total NET/GROSS),
                    // jamais touché par ce chemin jusqu'ici — même trou
                    // que celui corrigé plus tôt ce soir pour un
                    // changement de WO.
                    rafraichirCumulWo();
                    android.widget.Toast.makeText(getContext(),
                        "Livraison annulée — registre prêt",
                        android.widget.Toast.LENGTH_SHORT).show();
                });

            } catch (Exception e) {
                cancelInProgress = false;
                android.util.Log.e("Annuler", "ERR: " + e.getMessage());
                try { com.pa.lcr.lcp.log.LogBus.err(node, "RegisterTabFragment.Annuler", e); } catch (Exception ignored) {}
                ui.post(() -> {
                    if (btnAnnuler  != null) btnAnnuler.setEnabled(true);
                    if (btnConnect  != null) btnConnect.setEnabled(true);
                    if (btnA        != null) btnA.setEnabled(true);
                    if (btnB        != null) btnB.setEnabled(true);
                    if (btnC        != null) btnC.setEnabled(true);
                    if (btnContinue != null) btnContinue.setEnabled(true);
                    if (btnFinish   != null) btnFinish.setEnabled(true);
                    if (btnRetourWO != null) btnRetourWO.setEnabled(true);
                    android.widget.Toast.makeText(getContext(),
                        "Erreur annulation: " + e.getMessage(),
                        android.widget.Toast.LENGTH_SHORT).show();
                });
            }
        });
    }

    // ✅ Scan auto produits (4 août 2026, demande Paul) — appelé une seule fois
    // par activation de tab (onTabActivated), pas à chaque transition CONNECTED.
    // Vérifie d'abord le cache local (RegisterProductStore) avant de lancer un
    // vrai scan matériel : si des produits sont déjà connus pour ce serial+node,
    // on réapplique juste le cache (rapide, pas d'IO registre). Sinon on lance
    // lancerScanProduits() (le même scan que le bouton manuel "🔍 Scan produits").
    private void autoScanProduitsSiNecessaire() {
        autoScanProduitsSiNecessaire(null);
    }

    // ✅ AJOUTÉ (28 août 2026, demande Paul — "chaque point doit donner sa
    // confirmation avant de passer au suivant") — doneSignal (optionnel,
    // null pour tous les autres appelants) permet à l'étape PRODUIT de
    // vraiment attendre la décision RAPIDE (cache local ou
    // LcrDeliveryStatusDb) avant de continuer — mais PAS le scan matériel
    // complet lui-même (16 slots, plusieurs secondes) : celui-là continue
    // de tourner en arrière-plan sans bloquer l'init, exactement comme
    // avant. doneSignal se décompte dès que la DÉCISION rapide est prise
    // (trouvé ou pas), jamais après un scan matériel complet.
    private void autoScanProduitsSiNecessaire(java.util.concurrent.CountDownLatch doneSignal) {
        // ✅ CORRIGÉ (27 août 2026, demande Paul — "il n'est pas supposé
        // avoir ceci... si je viens de cliquer sur NEW") — trouvé LE vrai
        // trou : cette méthode n'avait JAMAIS de garde sur
        // produitDejaResoluPourCetteSession, contrairement à
        // applierDescriptionsProduits(). Un scan matériel complet (16
        // slots) pouvait donc se redéclencher à CHAQUE activation de tab
        // (chaque fois que la section PRODUIT de runInitSequence() tourne
        // — y compris juste au moment de cliquer NEW), même si le produit
        // était déjà résolu avec succès plus tôt dans la même session —
        // confirmé par log réel : scan complet démarré 624ms avant
        // RUNNING_FLOWING-DÉBUT, causant la contention avec le tick
        // (Queued timeout 0x26) qu'on vient de corriger séparément. Le
        // vrai correctif est ICI, à la source — ne jamais relancer un
        // scan matériel une fois déjà résolu, peu importe combien de fois
        // cette méthode est appelée.
        if (produitDejaResoluPourCetteSession) {
            LogBus.api(node, "[SCAN-AUTO] sauté — produit déjà résolu pour cette session, aucun scan matériel nécessaire");
            signalerFinScanProduit(doneSignal);
            return;
        }
        // ✅ AJOUTÉ (24 août 2026, demande Paul — "je ne vois pas le scan de
        // produit... je ne vois pas que le scan en premier") — trouvé :
        // TOUTES les sorties anticipées de cette méthode étaient
        // complètement silencieuses, aucun log nulle part — impossible de
        // savoir laquelle se déclenchait sans deviner. Journalisées ici,
        // une par une, pour que la prochaine session de test le confirme.
        if (!isAdded() || getView() == null || controller == null) {
            // ✅ CORRIGÉ (2 sept 2026, demande Paul — "voici le hicup") —
            // trouvé, confirmé par log réel : cette fonction abandonnait
            // INSTANTANÉMENT si le fragment n'était pas encore isAdded()
            // — et runSectionWithRetry() (l'appelant) n'a lui non plus
            // aucun délai entre ses 3 tentatives. Résultat : les 3
            // tentatives se produisaient presque simultanément, avant
            // même que le fragment n'ait eu la chance de finir de
            // s'attacher (quelques dizaines de ms après onCreate(),
            // le deep link arrivant parfois plus vite que ce cycle de
            // vie Android). PRODUIT/COMPARAISON_TICKET tombaient donc
            // en DÉGRADÉ à tort. Court délai ici, avant d'abandonner,
            // pour laisser une vraie chance au fragment de s'attacher.
            if (!isAdded()) {
                try { Thread.sleep(150); } catch (InterruptedException ignored) {}
            }
            if (!isAdded() || getView() == null || controller == null) {
                android.util.Log.i("RegisterTabFragment", "autoScanProduitsSiNecessaire: abandon — "
                    + "isAdded=" + isAdded() + " getView()=" + (getView() != null) + " controller=" + (controller != null));
                signalerFinScanProduit(doneSignal);
                return;
            }
        }
        if (autoProductScanInFlight) {
            android.util.Log.i("RegisterTabFragment", "autoScanProduitsSiNecessaire: abandon — "
                + "autoProductScanInFlight déjà true (cette instance)");
            signalerFinScanProduit(doneSignal);
            return;
        }
        // ✅ CORRIGÉ (24 août 2026, demande Paul — "zéro scan des produits,
        // tu as tout ce qu'il faut pour que ce soit là") — trouvé, avec
        // certitude cette fois : DeliveryState a un état IDLE, distinct de
        // CONNECTED. Le garde exigeait littéralement CONNECTED — si le
        // registre se stabilise sur IDLE après connexion (état tout aussi
        // valide pour scanner, aucune livraison en cours), ce garde
        // rejetait SYSTÉMATIQUEMENT, à chaque tentative, pour toujours —
        // pas un problème de délai, un vrai blocage permanent. Élargi pour
        // accepter tout état "au repos" (ni en livraison, ni déconnecté).
        com.pa.lcr.lcp.DeliveryState stActuel = controller.getState();
        boolean etatAcceptablePourScan = stActuel == DeliveryState.CONNECTED
                || stActuel == DeliveryState.IDLE
                || stActuel == DeliveryState.PRESTART;
        // ✅ RETOUR EN ARRIÈRE (28 août 2026, demande Paul — "si je suis
        // en running_flowing, le scan ne peut être fait car le registre
        // est occupé... la vraie solution est d'avoir tout dans le json
        // du départ") — mon élargissement précédent (autoriser le scan
        // pendant RUNNING_FLOWING/RUNNING_PAUSED en reprise) était une
        // MAUVAISE direction : le registre est GENUINEMENT occupé
        // pendant le flux — le scan ne peut pas y réussir, peu importe
        // combien de temps on le laisse essayer (confirmé par log réel :
        // scan démarré, jamais conclu avant la fin de la livraison, 35s
        // plus tard). La vraie protection d'origine reste correcte —
        // CONNECTED/IDLE/PRESTART seulement. La récupération doit lire
        // l'existant (JSON/BD écrits À L'ARMEMENT, quand le registre
        // était libre), pas retenter un scan impossible.
        if (!etatAcceptablePourScan) {
            LogBus.api(node, "[SCAN-AUTO] abandon — état=" + stActuel
                + " (accepté: CONNECTED/IDLE/PRESTART) — pas encore prêt à scanner");
            signalerFinScanProduit(doneSignal);
            return; // état a pu changer entretemps
        }
        final String serialId = (serialFromArgs != null && !serialFromArgs.trim().isEmpty())
                ? serialFromArgs.trim() : null;
        if (serialId == null) {
            LogBus.api(node, "[SCAN-AUTO] abandon — serialFromArgs vide/null");
            signalerFinScanProduit(doneSignal);
            return;
        }

        // ✅ FIX CRITIQUE (10 août 2026) — verrou GLOBAL, partagé entre
        // toutes les instances de fragment pour ce registre précis — voir
        // commentaire complet sur autoProductScanInFlightGlobal. Si une
        // AUTRE instance a déjà ce registre en cours de scan, on abandonne
        // ici, avant même de lancer quoi que ce soit.
        final String globalKey = node + ":" + serialId;
        if (!autoScanLockAcquire(globalKey)) {
            LogBus.api(node, "[SCAN-AUTO] abandon — déjà en cours pour " + globalKey
                + " (autre instance de fragment, OU verrou resté coincé d'un essai précédent)");
            signalerFinScanProduit(doneSignal);
            return;
        }
        LogBus.api(node, "[SCAN-AUTO] démarrage — serial=" + serialId + " node=" + node);

        autoProductScanInFlight = true;
        try {
            bg.execute(() -> {
            boolean cacheDisponible = false;
            try {
                com.pa.lcr.lcp.storage.RegisterProductStore store =
                        new com.pa.lcr.lcp.storage.RegisterProductStore(requireContext());
                java.util.List<com.pa.lcr.lcp.storage.RegisterProductStore.Row> rows = store.getAll(serialId, node);
                store.close();
                cacheDisponible = !rows.isEmpty();
            } catch (Exception e) {
                android.util.Log.w("RegisterTabFragment", "autoScanProduitsSiNecessaire: lecture cache ERR: " + e.getMessage());
                try { com.pa.lcr.lcp.log.LogBus.err(node, "RegisterTabFragment.autoScanProduitsSiNecessaire", e); } catch (Exception ignored) {}
            }

            if (cacheDisponible) {
                android.util.Log.i("RegisterTabFragment", "Auto-scan produits — cache déjà présent pour serial="
                        + serialId + " node=" + node + ", pas de re-scan matériel");
                applierDescriptionsProduits(serialId, node);
                autoProductScanInFlight = false;
                autoScanLockRelease(globalKey);
                signalerFinScanProduit(doneSignal);
            } else {
                // ✅ CORRIGÉ (28 août 2026, demande Paul — "on s'en calisse,
                // on a l'info dans la table, on a l'info du produit selon
                // le ticket qui vient d'être fait, toute l'info est là" —
                // suite à un scan matériel qui prenait plus de 8 secondes
                // à démarrer et ne finissait jamais dans la fenêtre de
                // test) — avant de lancer un scan matériel complet (16
                // slots, plusieurs secondes, plusieurs lectures LCP par
                // slot), vérifier d'abord LcrDeliveryStatusDb — la
                // DERNIÈRE livraison réellement complétée pour ce #série a
                // déjà son produit_no enregistré, sans aucune lecture
                // registre nécessaire. Le produit dans la citerne ne
                // change pas d'un ticket à l'autre sur le même camion —
                // cette valeur est fiable et immédiatement disponible.
                int produitDerniereLivraison = -1;
                try {
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbDerniere =
                            new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                    try {
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow derniere =
                                dbDerniere.getLastDeliveryForSerial(serialId);
                        if (derniere != null && derniere.produitNo > 0) {
                            produitDerniereLivraison = derniere.produitNo;
                        }
                    } finally {
                        try { dbDerniere.close(); } catch (Exception ignored) {}
                    }
                } catch (Exception e) {
                    android.util.Log.w("RegisterTabFragment", "autoScanProduitsSiNecessaire: lecture LcrDeliveryStatusDb ERR: " + e.getMessage());
                }

                if (produitDerniereLivraison > 0 && produitDerniereLivraison <= 16) {
                    final int idxDerniere = produitDerniereLivraison;
                    android.util.Log.i("RegisterTabFragment", "Auto-scan produits — trouvé dans LcrDeliveryStatusDb (dernière livraison), produit=" + idxDerniere);
                    // ✅ CORRIGÉ (28 août 2026, demande Paul — "je n'ai pas
                    // le code produit, la description produit, le type
                    // produit... le scan comme le bouton scan produits n'a
                    // pas été exécuté") — trouvé : LcrDeliveryStatusDb ne
                    // contient QU'UN numéro brut, jamais description/code/
                    // type. Ce bloc appliquait ce numéro brut puis posait
                    // produitDejaResoluPourCetteSession=true SANS CONDITION
                    // — bloquant le vrai scan matériel pour de bon, même
                    // quand RegisterProductStore (le cache LOCAL, qui LUI
                    // a les vraies descriptions) était vide et n'avait
                    // donc rien de mieux à offrir que ce numéro brut. Même
                    // principe que COMPARAISON_TICKET déjà corrigé plus
                    // tôt aujourd'hui : n'applique ce numéro brut que
                    // comme PROVISOIRE (pose le flag SEULEMENT si un vrai
                    // label existait déjà dans RegisterProductStore) —
                    // sinon, laisse le vrai scan matériel se déclencher
                    // juste après pour obtenir la vraie description/code/
                    // type et peupler RegisterProductStore pour de bon.
                    final boolean[] vraiLabelTrouve = {false};
                    ui.post(() -> {
                        try {
                            if (!isAdded() || getView() == null) return;
                            String label = String.valueOf(idxDerniere);
                            try {
                                com.pa.lcr.lcp.storage.RegisterProductStore storeLabel =
                                        new com.pa.lcr.lcp.storage.RegisterProductStore(requireContext());
                                try {
                                    com.pa.lcr.lcp.storage.RegisterProductStore.Row rowLabel =
                                            storeLabel.findByNoteIdx(serialId, idxDerniere);
                                    if (rowLabel != null) {
                                        label = rowLabel.toSpinnerLabel();
                                        vraiLabelTrouve[0] = true;
                                    }
                                } finally {
                                    try { storeLabel.close(); } catch (Exception ignored) {}
                                }
                            } catch (Exception ignored) {}
                            if (spnProduct != null) spnProduct.setText(label, false);
                            initValidatedProductIdx = idxDerniere - 1;
                            if (vraiLabelTrouve[0]) {
                                produitDejaResoluPourCetteSession = true;
                            }
                        } finally {
                            autoProductScanInFlight = false;
                            autoScanLockRelease(globalKey);
                            signalerFinScanProduit(doneSignal);
                            if (!vraiLabelTrouve[0]) {
                                if (controller != null && controller.scanInProgress) {
                                    android.util.Log.i("RegisterTabFragment", "Auto-scan produits — vrai scan déjà en cours (autre déclencheur), pas de doublon");
                                } else {
                                    android.util.Log.i("RegisterTabFragment", "Auto-scan produits — LcrDeliveryStatusDb n'avait qu'un numéro brut (pas de description/code/type en cache) — lancement du vrai scan matériel pour l'affiner");
                                    lancerScanProduits();
                                }
                            }
                        }
                    });
                    return;
                }

                android.util.Log.i("RegisterTabFragment", "Auto-scan produits — aucun cache et aucune livraison antérieure trouvée pour serial="
                        + serialId + " node=" + node + ", lancement scan matériel");
                ui.post(() -> {
                    try {
                        lancerScanProduits();
                    } finally {
                        autoProductScanInFlight = false;
                        autoScanLockRelease(globalKey);
                        // ✅ decompte ici (decision rapide prise : aucun
                        // raccourci trouve, scan materiel declenche) - ne
                        // bloque JAMAIS sur la fin reelle du scan lui-meme.
                        signalerFinScanProduit(doneSignal);
                    }
                });
            }
            });
        } catch (Exception schedulingErr) {
            // ✅ FIX (10 août 2026) — si bg.execute() lui-même échoue à
            // planifier (ex. executor fermé), le verrou global doit quand
            // même se libérer — sinon il resterait bloqué pour toujours,
            // empêchant tout futur scan pour ce registre.
            autoProductScanInFlight = false;
            autoScanLockRelease(globalKey);
            signalerFinScanProduit(doneSignal);
            android.util.Log.w("RegisterTabFragment", "autoScanProduitsSiNecessaire: échec de planification: " + schedulingErr.getMessage());
        }
    }

    // ✅ AJOUTÉ (25 août 2026, demande Paul — "on a un fichier json dans
    // download de la dernière livraison... il manque le mappage produit
    // du ticket vs ce qui est scanné dans le registre") — trouvé : le
    // fichier de backup (filgo_livraison_*.json, survit à une BD vierge —
    // contrairement à lastResultJson, un champ EN MÉMOIRE qui se vide au
    // redémarrage de l'app) contient bien active_product/description/
    // code/type — mais imbriqué en String sous "payload_complet", jamais
    // lu par mon repli précédent (qui ne vérifiait que lastResultJson).
    // Cette méthode lit le vrai fichier persistant, pour un repli qui
    // survit vraiment à un redémarrage d'app + BD vierge, pas juste à un
    // changement de tab dans la même session.
    // ✅ CORRIGÉ (26 août 2026, demande Paul — "tu n'as pas vu dans le code
    // qu'il n'y avait pas de code produit????") — j'avais construit cette
    // méthode en SUPPOSANT la structure de payload_complet sans jamais
    // vérifier le vrai fichier écrit. Confirmé par le vrai fichier de Paul :
    // payload_complet est un simple "tick" snapshot (ticketNo/net/gross/
    // state...) — ne contient JAMAIS active_product, structurellement.
    // Cette méthode ne peut donc jamais fonctionner — remplacée par la
    // vraie source : delivery_summary.result_json (table SQLite LOCALE,
    // déjà correctement peuplée avec active_product/description/code/type
    // — confirmé directement dans une vraie base de données de Paul),
    // via DeliveryLogStore.getLatestResultBySerial(), déjà existante,
    // jamais utilisée jusqu'ici pour cet usage précis.
    // ✅ ÉLARGI (26 août 2026, demande Paul — "on parle toujours du dernier
    // ticket_number ou sales_number présent dans le registre... capable de
    // tenir compte de toutes les variables") — accepte maintenant le
    // ticket EN PLUS du #série. ticketPourScan (voir appelant) hérite déjà
    // du repli ticket→sale_no (readTicketNo23Uncached, fix anti-zéro de ce
    // matin) — donc peu importe lequel des deux le registre expose,
    // c'est déjà la bonne valeur ici. Priorité : recherche par ticket
    // précis d'abord (plus fiable si plusieurs livraisons sur le même
    // registre), repli sur #série seul (le plus récent, peu importe le
    // ticket) si le ticket ne donne rien.
    // ✅ MODIFIÉ (21 déc 2026, demande Paul — « si le dernier ticket est un dev et que je suis en prod, on fait comme s'il n'y avait
    // pas de ticket ») — règle STRICTE : le produit/preset du dernier ticket ne sont restaurés que si le ticket du registre
    // (#série + numéro) existe dans les données de l'environnement ACTIF (bases et JSON de secours déjà séparés par environnement).
    // Avant, un ticket introuvable retombait sur « la dernière livraison de ce #série » = une AUTRE livraison, parfois d'un autre
    // ticket, dont le produit et le preset étaient appliqués à l'écran. Maintenant : ticket inconnu de cet environnement (ou illisible)
    // → aucune restauration, comme s'il n'y avait pas de ticket.
    private org.json.JSONObject lireActiveProductDepuisDeliverySummary(String ticketNo, String serialId) {
        try {
            final String ticketCherche = (ticketNo == null) ? "" : ticketNo.trim();
            if (ticketCherche.isEmpty()) {
                LogBus.api(node, "[PRODUIT-CACHE] ticket du registre illisible — aucune restauration (l'environnement du dernier ticket ne peut pas être vérifié)");
                return null;
            }
            com.pa.lcr.lcp.storage.DeliveryLogStore store =
                    new com.pa.lcr.lcp.storage.DeliveryLogStore(requireContext());
            com.pa.lcr.lcp.storage.DeliveryLogStore.LatestResultRow row = store.getLatestResultByTicketNo(ticketCherche);
            if (row != null) LogBus.api(node, "[PRODUIT-CACHE] trouvé par ticket précis=" + ticketCherche);
            if (row != null && row.resultJson != null && !row.resultJson.trim().isEmpty()) {
                org.json.JSONObject j = new org.json.JSONObject(row.resultJson);
                String serialJson = j.optString("serial_id", "").trim();
                if (!serialJson.isEmpty() && serialId != null && !serialId.trim().isEmpty() && !serialJson.equals(serialId.trim())) {
                    LogBus.api(node, "[PRODUIT-CACHE] ticket " + ticketCherche + " trouvé mais pour un autre registre (#série " + serialJson
                            + " ≠ " + serialId.trim() + ") — ignoré");
                } else if (j.has("active_product") && !j.isNull("active_product")) {
                    return j;
                }
            }
            // ✅ AJOUTÉ (28 août 2026, demande Paul — "sur une bd vierge,
            // j'ai un trou sur une livraison annulée lorsque je reviens
            // dans le tab") — trouvé : une ANNULATION s'écrit dans
            // LcrDeliveryStatusDb (filgo_delivery_status), JAMAIS dans
            // delivery_summary (DeliveryLogStore, ce que ce bloc vient de
            // consulter ci-dessus) — deux tables séparées. Sur une vraie
            // BD vierge où la toute première activité est une annulation,
            // delivery_summary n'a rien d'utile, et ce chemin de
            // restauration tombait dans le vide. Repli supplémentaire ici
            // — même principe déjà établi aujourd'hui pour le produit
            // (LcrDeliveryStatusDb.getLastDeliveryForSerial(), qui LUI
            // contient bien les annulations, sans filtre de type).
            // active_product peut légitimement être absent pour une
            // annulation (rien n'a été vraiment confirmé) — ticket_no/
            // sale_no restent utiles quand même, donc pas la même
            // exigence stricte que le chemin normal ci-dessus.
            if (serialId != null && !serialId.trim().isEmpty()) {
                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbFallback =
                        new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                try {
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow rowFallback =
                            dbFallback.getLastDeliveryForSerial(serialId.trim());
                    // Règle stricte : cette ligne n'est utilisée que si c'est BIEN le ticket du registre.
                    if (rowFallback != null && !ticketCherche.equals(rowFallback.ticketNo == null ? "" : rowFallback.ticketNo.trim())
                            && !ticketCherche.equals(rowFallback.saleNo == null ? "" : rowFallback.saleNo.trim())) {
                        rowFallback = null;
                    }
                    if (rowFallback != null) {
                        LogBus.api(node, "[PRODUIT-CACHE] repli LcrDeliveryStatusDb (delivery_summary vide) — type="
                                + rowFallback.type + " ticket=" + rowFallback.ticketNo);
                        org.json.JSONObject jf = new org.json.JSONObject();
                        if (rowFallback.ticketNo != null) jf.put("ticket_no", rowFallback.ticketNo);
                        if (rowFallback.saleNo != null) jf.put("sale_no", rowFallback.saleNo);
                        if (rowFallback.produitNo > 0) {
                            jf.put("active_product", rowFallback.produitNo);
                        }
                        if (rowFallback.presetL > 0) jf.put("preset_requested", rowFallback.presetL);
                        return jf;
                    }
                } finally {
                    try { dbFallback.close(); } catch (Exception ignored) {}
                }
            }
            LogBus.api(node, "[PRODUIT-CACHE] ticket " + ticketCherche + " absent de l'environnement actif — ignoré (dernier ticket d'un autre "
                    + "environnement ou inconnu) : aucune restauration du produit ni du preset");
            return null;
        } catch (Exception e) {
            android.util.Log.w("RegisterTabFragment", "lireActiveProductDepuisDeliverySummary ERR: " + e.getMessage());
            return null;
        }
    }

    private void lancerScanProduits() {
        DeliveryController c = controller;
        if (c == null) {
            android.widget.Toast.makeText(requireContext(), "Registre non connecté", android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        com.pa.lcr.lcp.DeliveryState st = c.getState();
        if (st == com.pa.lcr.lcp.DeliveryState.RUNNING_FLOWING
                || st == com.pa.lcr.lcp.DeliveryState.RUNNING_PAUSED
                || st == com.pa.lcr.lcp.DeliveryState.ENDING) {
            android.widget.Toast.makeText(requireContext(), "Impossible pendant une livraison", android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        if (btnScanProducts != null) { btnScanProducts.setEnabled(false); btnScanProducts.setText("⏳ Scan..."); }
        final String serialId = (serialFromArgs != null && !serialFromArgs.trim().isEmpty()) ? serialFromArgs.trim() : null;
        // ✅ AJOUTÉ (24 août 2026, demande Paul — "la section produit n'est
        // pas rafraîchie avec le produit de la livraison correspondant")
        // — lu ici aussi (déjà lu dans la section PRODUIT de l'init, mais
        // celle-là abandonnait avant que CE scan-ci ait fini — voir
        // commentaire plus haut sur le timing). Permet à CE scan de
        // sélectionner directement le bon produit dès qu'il termine,
        // peu importe si la section d'init a déjà abandonné entre-temps.
        final String produitDeepLinkPourScan = (getArguments() != null) ? getArguments().getString("produit") : null;
        // ✅ CORRIGÉ (26 août 2026, demande Paul — "c'est pas compliqué...
        // un bloc après l'autre") — au lieu d'attendre RETOUR_WO (qui vient
        // APRÈS dans la séquence d'init, causant le besoin d'une relance
        // après coup), lit le ticket DIRECTEMENT du registre ici, tout de
        // suite — api_registerValidate() le fait déjà en une lecture
        // légère (Field #23, pas de Dataverse/WO). Un seul passage, propre :
        // ticket → produit attendu → scan → correspondance → application.
        final String[] ticketPourScanHolder = {lastKnownTicketNo};
        if (ticketPourScanHolder[0] == null || ticketPourScanHolder[0].trim().isEmpty()) {
            try {
                if (c != null) {
                    com.pa.lcr.lcp.ApiResult rv = c.api_registerValidate(
                            null, node > 0 ? Integer.valueOf(node) : null, null, null, null, false);
                    if (rv != null && rv.data != null) {
                        String t = rv.data.optString("ticket_no", null);
                        if (t != null && !t.trim().isEmpty() && !"0".equals(t.trim())) {
                            ticketPourScanHolder[0] = t.trim();
                            LogBus.api(node, "[SCAN] ticket lu directement du registre pour la correspondance: " + t.trim());
                        }
                    }
                }
            } catch (Exception e) {
                android.util.Log.w("RegisterTabFragment", "lancerScanProduits: lecture ticket directe ERR: " + e.getMessage());
            }
        }
        final String ticketPourScan = ticketPourScanHolder[0];
        ui.post(() -> { if (txtLive != null) txtLive.setText("🔍 Scan produits 1 / 16..."); });
        safeBg(() -> {
          // ✅ CORRIGÉ (24 août 2026, demande Paul — "il faut s'assurer que
          // rien n'intervienne") — trouvé : scanInProgress (le champ existe
          // déjà dans DeliveryController, et le keep-alive de
          // RegisterSessionManager le vérifie déjà pour se suspendre) n'était
          // JAMAIS posé ici — même bug que printInProgress avant le
          // correctif de ce matin. Le keep-alive continuait donc de se
          // battre pour le verrou LCP pendant tout le scan, pouvant causer
          // exactement le genre d'échec/non-complétion décrit. Garanti
          // retiré via finally, peu importe le chemin de sortie (succès,
          // échec après 3 tentatives, exception imprévue).
          c.scanInProgress = true;
          try {
            // ✅ FIX CRITIQUE (11 août 2026, demande Paul — trouvé via
            // logcat : "Auto-scan produits" abandonnait complètement dès le
            // premier rc=0x26, alors que LcpLink documente explicitement
            // que rc=0x26 sur un GET_* est un "busy/skip" volontaire, PAS
            // une erreur définitive (voir en-tête de LcpLink.java) —
            // spécialement probable juste après une reconnexion, quand le
            // scan et le sondage live se disputent le registre en même
            // temps. Réessaie jusqu'à 3 fois avec un court délai avant
            // d'abandonner pour de vrai.
            int tentativesRestantes = 3;
            while (tentativesRestantes > 0) {
                tentativesRestantes--;
                try {
                if (tabTransportKey != null)
                    com.pa.lcr.lcp.transport.MediaTransportManager.get(requireContext()).activateExclusive(tabTransportKey, "SCAN_PRODUITS");
                java.util.List<com.pa.lcr.lcp.LcpLink.ProductScanResult> results =
                    c.api_scanProductNames(msg -> {
                        LogBus.api(node, "[SCAN] " + msg);
                        try {
                            int colon = msg.indexOf(':');
                            int n = Integer.parseInt(msg.substring("Produit ".length(), colon).trim());
                            String d = msg.substring(colon + 1).trim();
                            ui.post(() -> { if (isAdded() && getView() != null && txtLive != null) txtLive.setText("🔍 Scan " + n + " / 16" + (d.isEmpty() ? "" : "  —  " + d)); });
                        } catch (Exception ignored) {}
                    });
                if (serialId != null) {
                    com.pa.lcr.lcp.storage.RegisterProductStore store = new com.pa.lcr.lcp.storage.RegisterProductStore(requireContext());
                    store.upsertAll(serialId, node, results);
                    store.close();
                }
                final String[] labels = new String[16];
                for (int i = 0; i < 16; i++) labels[i] = String.valueOf(i + 1);
                final int[] propaneRef = {-1};
                // ✅ AJOUTÉ (24 août 2026, demande Paul) — correspondance
                // texte réelle avec produitDeepLink (le produit attendu par
                // le ticket) — même normalisation que
                // RegisterProductStore.Row.matchesName(), pas une
                // comparaison exacte sensible à la casse/tirets. Priorité
                // sur le repli propane : si le nom du ticket matche un
                // vrai produit scanné, c'est plus précis qu'un simple flag
                // isPropane.
                final int[] matchRef = {-1};
                String produitNorm = (produitDeepLinkPourScan != null)
                        ? produitDeepLinkPourScan.trim().toLowerCase(java.util.Locale.ROOT)
                                .replace("-", " ").replace("_", " ").replaceAll("\\s+", " ")
                        : null;
                for (com.pa.lcr.lcp.LcpLink.ProductScanResult r : results) {
                    int idx = r.noteIdx - 1;
                    if (idx >= 0 && idx < 16) labels[idx] = r.toSpinnerLabel();
                    if (r.isPropane && propaneRef[0] == -1) propaneRef[0] = r.noteIdx;
                    if (produitNorm != null && !produitNorm.isEmpty() && !r.description.isEmpty()) {
                        String descNorm = r.description.trim().toLowerCase(java.util.Locale.ROOT)
                                .replace("-", " ").replace("_", " ").replaceAll("\\s+", " ");
                        if (matchRef[0] == -1 && (descNorm.equals(produitNorm)
                                || descNorm.contains(produitNorm) || produitNorm.contains(descNorm))) {
                            matchRef[0] = r.noteIdx;
                        }
                    }
                }
                // ✅ AJOUTÉ (24 août 2026, demande Paul — "le lien du produit
                // du dernier ticket n'est pas rafraîchi dans le tab") —
                // troisième niveau de repli : si ni le deep link (vide
                // quand le tab vient d'une reconnexion automatique, pas
                // d'un vrai nouveau deep link) ni le flag propane ne
                // donnent de correspondance, tente le dernier ticket connu
                // via DeepLinkHandler.lastResultJson.payload.active_product
                // — le même champ déjà câblé pour le repli "BD vierge",
                // mais qui ne s'appliquait jamais une fois le scan réussi.
                int lastTicketIdx = -1;
                final double[] presetDuTicketPourApplication = {-1};
                if (matchRef[0] == -1 && propaneRef[0] == -1) {
                    // ✅ AJOUTÉ (26 août 2026, demande Paul — "il manque la
                    // partie de l'application du produit et preset d'avant,
                    // nous avons un délai qui fait qu'on ne sait pas ce qui
                    // arrive") — message visuel explicite pendant cette
                    // recherche (lastResultJson puis delivery_summary),
                    // pour que l'utilisateur voie ce qui se passe pendant
                    // le délai, au lieu de rien du tout.
                    showInitGuide(MSG_GUIDE_DERNIER_TICKET);
                    // Garde-fou : si le scan ne se termine jamais, le message s'efface quand même après 15 s.
                    try { ui.postDelayed(() -> fadeOutInitGuideSiMessage(MSG_GUIDE_DERNIER_TICKET), 15_000L); } catch (Throwable ignoredGf) {}
                    try {
                        String lrj = com.pa.lcrdemo.DeepLinkHandler.lastResultJson;
                        if (lrj != null) {
                            org.json.JSONObject j = new org.json.JSONObject(lrj);
                            org.json.JSONObject payload = j.optJSONObject("payload");
                            if (payload != null && payload.has("active_product") && !payload.isNull("active_product")) {
                                int idx = payload.optInt("active_product", -1);
                                if (idx > 0 && idx <= 16) lastTicketIdx = idx;
                            }
                        }
                    } catch (Exception ignored) {}
                    // ✅ CORRIGÉ (26 août 2026) — repli SUPPLÉMENTAIRE sur
                    // delivery_summary.result_json (table SQLite LOCALE,
                    // confirmée correctement peuplée — voir commentaire
                    // complet sur lireActiveProductDepuisDeliverySummary).
                    // Tenté seulement si lastResultJson n'a rien donné.
                    if (lastTicketIdx == -1) {
                        org.json.JSONObject backupPayload = lireActiveProductDepuisDeliverySummary(ticketPourScan, serialId);
                        if (backupPayload != null) {
                            int idx = com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.optFirstInt(backupPayload, -1, "active_product", "product_number");
                            if (idx > 0 && idx <= 16) {
                                lastTicketIdx = idx;
                                LogBus.api(node, "[SCAN] dernier ticket connu récupéré depuis delivery_summary "
                                        + "(BD locale), pas lastResultJson (probablement app redémarrée)");
                            }
                            // ✅ AJOUTÉ (26 août 2026, demande Paul — "si tu es
                            // capable de m'appliquer le produit selon le
                            // ticket tu as aussi en même temps le preset du
                            // dernier ticket") — même JSON, même appel, aucune
                            // recherche supplémentaire nécessaire.
                            double pn = com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.optFirstDouble(backupPayload, -1, "preset_requested", "preset_net_l");
                            if (pn > 0) presetDuTicketPourApplication[0] = pn;
                        }
                    }
                }
                // ✅ AJOUTÉ (21 déc 2026, demande Paul — « il faut qu'il indique dans Support que le produit du ticket ne correspond pas
                // au produit dans le registre ») — aucun produit de ticket exploitable (ticket absent de l'environnement actif, d'un autre
                // environnement, ou illisible) : le produit du registre ne peut pas être confirmé par le ticket. Trace visible dans Support.
                if (matchRef[0] == -1 && propaneRef[0] == -1 && lastTicketIdx == -1) {
                    LogBus.api(node, "[PRODUIT-TICKET] ⚠ le produit du dernier ticket (n° " + (ticketPourScan == null || ticketPourScan.trim().isEmpty() ? "illisible" : ticketPourScan.trim())
                            + ") ne correspond pas au produit du registre : ce ticket est absent de l'environnement actif (ticket d'un autre environnement "
                            + "ou inconnu) — aucun produit ni preset restauré, le produit du registre est conservé tel quel");
                }
                final int lastTicketIdxFinal = lastTicketIdx;
                final double presetDuTicketFinal = presetDuTicketPourApplication[0];
                final int idxSelectionne = matchRef[0] > 0 ? matchRef[0] : (propaneRef[0] > 0 ? propaneRef[0] : lastTicketIdxFinal);
                final boolean parCorrespondanceTexte = matchRef[0] > 0;
                final boolean parDernierTicket = matchRef[0] == -1 && propaneRef[0] == -1 && lastTicketIdxFinal > 0;
                ui.post(() -> {
                    try {
                        if (spnProduct != null) spnProduct.setAdapter(new android.widget.ArrayAdapter<>(requireContext(), android.R.layout.simple_dropdown_item_1line, labels));
                        if (parDernierTicket && presetDuTicketFinal > 0 && edtPreset != null) {
                            edtPreset.setText(String.valueOf(presetDuTicketFinal));
                            LogBus.api(node, "[SCAN] preset du dernier ticket appliqué en même temps que le produit: "
                                    + presetDuTicketFinal + "L");
                        }
                        if (idxSelectionne > 0 && spnProduct != null) {
                            spnProduct.setText(labels[idxSelectionne - 1], false);
                            initValidatedProductIdx = idxSelectionne - 1; produitDejaResoluPourCetteSession = true;
                            String quoi = parCorrespondanceTexte ? "produit du ticket (\"" + produitDeepLinkPourScan + "\")"
                                    : parDernierTicket ? "dernier ticket connu" : "Propane";
                            if (txtLive != null) txtLive.setText("✅ Scan terminé — " + quoi + " — produit " + idxSelectionne);
                            android.widget.Toast.makeText(requireContext(), "✅ " + quoi + " — produit " + idxSelectionne + " sélectionné", android.widget.Toast.LENGTH_LONG).show();
                            LogBus.api(node, "[SCAN] sélection auto — produit=" + idxSelectionne + " ("
                                    + (parCorrespondanceTexte ? "correspondance texte deep link"
                                        : parDernierTicket ? "repli dernier ticket connu (lastResultJson ou delivery_summary)" : "repli propane") + ")");
                        } else {
                            if (txtLive != null) txtLive.setText("✅ Scan terminé — " + results.size() + " produits"
                                    + (produitDeepLinkPourScan != null ? " — aucune correspondance pour \"" + produitDeepLinkPourScan + "\"" : ""));
                            if (produitDeepLinkPourScan != null) {
                                LogBus.api(node, "[SCAN] aucune correspondance trouvée pour produit deep link=\"" + produitDeepLinkPourScan + "\"");
                            }
                        }
                    } finally {
                        if (btnScanProducts != null) { btnScanProducts.setEnabled(true); btnScanProducts.setText("🔍 Scan produits"); }
                        fadeOutInitGuideSiMessage(MSG_GUIDE_DERNIER_TICKET);
                    }
                });
                return; // succès — sort complètement, pas besoin de réessayer
            } catch (Exception e) {
                boolean busy = e.getMessage() != null && e.getMessage().contains("rc=0x26");
                if (busy && tentativesRestantes > 0) {
                    android.util.Log.w("RegisterTabFragment", "lancerScanProduits: rc=0x26 (occupé) — "
                        + "nouvel essai dans 500ms, " + tentativesRestantes + " tentative(s) restante(s)");
                    try { Thread.sleep(500); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    continue; // relance le while — pas un vrai échec, le registre était juste occupé
                }
                android.util.Log.e("RegisterTabFragment", "lancerScanProduits ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(node, "RegisterTabFragment.lancerScanProduits", e); } catch (Exception ignored) {}
                ui.post(() -> {
                    if (txtLive != null) txtLive.setText("❌ Scan ERR: " + e.getMessage());
                    if (btnScanProducts != null) { btnScanProducts.setEnabled(true); btnScanProducts.setText("🔍 Scan produits"); }
                    fadeOutInitGuideSiMessage(MSG_GUIDE_DERNIER_TICKET);
                });
                return;
            }
            }
          } finally {
              c.scanInProgress = false;
          }
        });
    }

    public void applierDescriptionsProduits(String serialId, int lcrNode) {
        if (serialId == null || serialId.isEmpty()) return;
        // ✅ CORRIGÉ (26 août 2026, demande Paul — "on a pas besoin de
        // valider le produit un coup que le premier scan a été complété...
        // jamais j'ai indiqué d'avoir une validation à tous les tickets")
        // — une fois le produit vraiment résolu pour cette session de tab
        // (pas juste le défaut "produit 1"), plus jamais besoin de
        // re-vérifier — le produit dans la citerne ne change pas d'un
        // ticket à l'autre sur le même camion. Centralisé ici, comme le
        // garde d'état actif juste en dessous — protège les trois
        // appelants (onTicketInfo, validateHeaderAsync,
        // autoScanProduitsSiNecessaire) en un seul endroit.
        if (produitDejaResoluPourCetteSession) {
            return;
        }
        // ✅ CORRIGÉ (26 août 2026, demande Paul — "pourquoi j'ai plusieurs
        // tentatives et produit-cache... il faut simplifier... j'ai encore
        // du lag pendant la livraison") — trouvé, confirmé par log réel :
        // TROIS appelants différents (onTicketInfo, validateHeaderAsync,
        // autoScanProduitsSiNecessaire) — je n'avais gardé QUE le premier.
        // Au lieu de garder chaque appelant individuellement (fragile, on
        // en oubliera toujours un), le garde vit maintenant ICI, à
        // l'entrée même de la méthode — protège TOUS les appelants,
        // présents et futurs, en un seul endroit.
        // ✅ SIMPLIFIÉ (26 août 2026) — même méthode centralisée.
        if (etatLivraisonActiveDetecte("applierDescriptionsProduits (entrée)")) {
            LogBus.api(node, "[PRODUIT-CACHE] applierDescriptionsProduits() sauté — livraison active");
            return;
        }
        // ✅ AJOUTÉ (25 août 2026, demande Paul — "je veux voir dans le log
        // de la relance de la correspondance produit car actuellement ça
        // ne marche pas") — trace complète, à chaque étape, pas juste au
        // déclenchement initial.
        LogBus.apiUntilChanged(node, "PRODUIT-CACHE.applier", "[PRODUIT-CACHE] applierDescriptionsProduits() appelée — serial=" + serialId
                + " node=" + lcrNode + " ticketConnu=" + lastKnownTicketNo);
        safeBg(() -> {
            try {
                // ✅ AJOUTÉ (26 août 2026, demande Paul) — deuxième
                // vérification, DANS la tâche elle-même — une tâche déjà
                // soumise avant le début de la livraison ne s'arrêtait pas
                // en cours de route, même si le garde d'entrée avait
                // raison au moment de l'appel. Confirmé par log réel : un
                // appel complétait tout son travail 80ms après le début de
                // RUNNING_FLOWING.
                if (etatLivraisonActiveDetecte("applierDescriptionsProduits (tâche en vol)")) {
                    LogBus.api(node, "[PRODUIT-CACHE] applierDescriptionsProduits() interrompue en cours de tâche — livraison devenue active");
                    return;
                }
                com.pa.lcr.lcp.storage.RegisterProductStore store = new com.pa.lcr.lcp.storage.RegisterProductStore(requireContext());
                java.util.List<com.pa.lcr.lcp.storage.RegisterProductStore.Row> rows = store.getAll(serialId, lcrNode);
                if (rows.isEmpty()) rows = store.getAll(serialId);
                store.close();
                if (rows.isEmpty()) {
                    // ✅ AJOUTÉ (24 août 2026, demande Paul — "BD vierge →
                    // récupérer depuis le JSON de la dernière livraison,
                    // avec type/description/code produit") — register_products
                    // vide (première utilisation, DB effacée...) — repli
                    // dégradé, mais complet cette fois (description+code+type,
                    // pas juste le numéro de slot), depuis
                    // DeepLinkHandler.lastResultJson.payload — voyage
                    // maintenant jusque-là via api_deliveryJobGet() (voir
                    // DeliveryController). Étiqueté clairement "récupéré",
                    // jamais confondu avec un vrai scan frais.
                    try {
                        String lrj = com.pa.lcrdemo.DeepLinkHandler.lastResultJson;
                        if (lrj != null) {
                            org.json.JSONObject j = new org.json.JSONObject(lrj);
                            org.json.JSONObject payload = j.optJSONObject("payload");
                            if (payload != null) {
                                Integer idx = payload.has("active_product") && !payload.isNull("active_product")
                                        ? payload.optInt("active_product", -1) : null;
                                String desc = payload.optString("active_product_description", null);
                                String code = payload.optString("active_product_code", null);
                                int type = payload.optInt("active_product_type", -1);
                                if (idx != null && idx > 0 && idx <= 16 && (desc != null || code != null)) {
                                    final String[] labelsFallback = new String[16];
                                    for (int i = 0; i < 16; i++) labelsFallback[i] = String.valueOf(i + 1);
                                    StringBuilder sb = new StringBuilder(String.valueOf(idx));
                                    if (desc != null && !desc.isEmpty()) sb.append(" - ").append(desc);
                                    if (code != null && !code.isEmpty()) sb.append(" (").append(code).append(")");
                                    if (type >= 0) sb.append(" [").append(com.pa.lcr.lcp.LcpLink.decodeProductType(type)).append("]");
                                    sb.append(" — récupéré, pas encore rescanné");
                                    labelsFallback[idx - 1] = sb.toString();
                                    final String curLabel = labelsFallback[idx - 1];
                                    ui.post(() -> {
                                        if (!isAdded() || getView() == null || spnProduct == null) return;
                                        spnProduct.setAdapter(new android.widget.ArrayAdapter<>(requireContext(),
                                                android.R.layout.simple_dropdown_item_1line, labelsFallback));
                                        spnProduct.setText(curLabel, false);
                                        if (txtLive != null) txtLive.setText("⚠️ Produit récupéré de la dernière livraison — scan recommandé pour confirmer");
                                    });
                                    LogBus.api(node, "[PRODUIT-FALLBACK] BD vierge — récupéré depuis lastResultJson : "
                                            + "slot=" + idx + " desc=" + desc + " code=" + code + " type=" + type);
                                }
                            }
                        }
                    } catch (Exception e2) {
                        android.util.Log.w("RegisterTabFragment", "applierDescriptions: repli lastResultJson ERR: " + e2.getMessage());
                    }
                    return;
                }
                final String[] labels = new String[16];
                for (int i = 0; i < 16; i++) labels[i] = String.valueOf(i + 1);
                for (com.pa.lcr.lcp.storage.RegisterProductStore.Row r : rows) {
                    int idx = r.noteIdx - 1;
                    if (idx >= 0 && idx < 16) labels[idx] = r.toSpinnerLabel();
                }
                // ✅ AJOUTÉ (24 août 2026, demande Paul — "à l'ouverture du
                // tab, je n'ai toujours pas le produit appliqué selon le
                // dernier ticket") — trouvé : cette branche (cache déjà
                // présent — le cas COURANT après le tout premier scan)
                // n'appliquait JAMAIS aucune sélection intelligente,
                // contrairement à lancerScanProduits() (le scan frais).
                // Même logique à trois niveaux ajoutée ici : deep link →
                // propane → dernier ticket connu (lastResultJson).
                final String produitDeepLinkPourCache = (getArguments() != null) ? getArguments().getString("produit") : null;
                String produitNormCache = (produitDeepLinkPourCache != null)
                        ? produitDeepLinkPourCache.trim().toLowerCase(java.util.Locale.ROOT)
                                .replace("-", " ").replace("_", " ").replaceAll("\\s+", " ")
                        : null;
                int matchIdx = -1, propaneIdx = -1;
                for (com.pa.lcr.lcp.storage.RegisterProductStore.Row r : rows) {
                    if (r.isPropane && propaneIdx == -1) propaneIdx = r.noteIdx;
                    if (produitNormCache != null && !produitNormCache.isEmpty() && !r.description.isEmpty()) {
                        String descNorm = r.description.trim().toLowerCase(java.util.Locale.ROOT)
                                .replace("-", " ").replace("_", " ").replaceAll("\\s+", " ");
                        if (matchIdx == -1 && (descNorm.equals(produitNormCache)
                                || descNorm.contains(produitNormCache) || produitNormCache.contains(descNorm))) {
                            matchIdx = r.noteIdx;
                        }
                    }
                }
                int lastTicketIdxCache = -1;
                if (matchIdx == -1 && propaneIdx == -1) {
                    String lrj = com.pa.lcrdemo.DeepLinkHandler.lastResultJson;
                    try {
                        if (lrj != null) {
                            org.json.JSONObject j = new org.json.JSONObject(lrj);
                            org.json.JSONObject payload = j.optJSONObject("payload");
                            if (payload != null && payload.has("active_product") && !payload.isNull("active_product")) {
                                int idx2 = payload.optInt("active_product", -1);
                                if (idx2 > 0 && idx2 <= 16) lastTicketIdxCache = idx2;
                            }
                        }
                    } catch (Exception e) {
                        LogBus.api(node, "[PRODUIT-CACHE] lastResultJson parse ERR: " + e.getMessage());
                    }
                    // ✅ CORRIGÉ (26 août 2026) — même correctif que
                    // lancerScanProduits() : delivery_summary.result_json
                    // (via serialId), pas le fichier backup (structurellement
                    // incapable de porter active_product — voir commentaire
                    // complet sur lireActiveProductDepuisDeliverySummary).
                    if (lastTicketIdxCache == -1) {
                        org.json.JSONObject backupPayloadCache = lireActiveProductDepuisDeliverySummary(lastKnownTicketNo, serialId);
                        if (backupPayloadCache != null) {
                            int idx2 = backupPayloadCache.optInt("active_product", -1);
                            if (idx2 > 0 && idx2 <= 16) {
                                lastTicketIdxCache = idx2;
                                LogBus.api(node, "[PRODUIT-CACHE] dernier ticket connu récupéré depuis le "
                                        + "backup JSON (Téléchargements), pas lastResultJson");
                            }
                        }
                    }
                }
                final int matchIdxF = matchIdx, propaneIdxF = propaneIdx, lastTicketIdxCacheF = lastTicketIdxCache;
                final int idxASelectionner = matchIdxF > 0 ? matchIdxF : (propaneIdxF > 0 ? propaneIdxF : lastTicketIdxCacheF);
                ui.post(() -> {
                    if (!isAdded() || getView() == null || spnProduct == null) return;
                    String cur = spnProduct.getText().toString();
                    // ✅ CORRIGÉ (24 août 2026, demande Paul — "le produit
                    // conséquent au dernier ticket n'est toujours pas
                    // rafraîchi") — trouvé : "cur non vide" incluait un
                    // simple placeholder numérique par défaut ("1", "2"...)
                    // — dès que N'IMPORTE QUOI était affiché, la
                    // correspondance ne se déclenchait jamais. Un numéro
                    // brut (juste des chiffres) n'est PAS une vraie
                    // sélection résolue — seul un texte contenant une
                    // description (via toSpinnerLabel(), format "N -
                    // description...") compte comme "déjà résolu, à
                    // préserver".
                    boolean curEstDejaResolu = !cur.trim().isEmpty() && !cur.trim().matches("\\d+");
                    spnProduct.setAdapter(new android.widget.ArrayAdapter<>(requireContext(), android.R.layout.simple_dropdown_item_1line, labels));
                    if (curEstDejaResolu) {
                        LogBus.apiUntilChanged(node, "PRODUIT-CACHE.preserve", "[PRODUIT-CACHE] valeur déjà résolue préservée sans changement: \"" + cur + "\" — "
                                + "correspondance trouvée (idxASelectionner=" + idxASelectionner + ") NON appliquée pour cette raison");
                        spnProduct.setText(cur, false);
                    } else if (idxASelectionner > 0 && idxASelectionner <= 16) {
                        spnProduct.setText(labels[idxASelectionner - 1], false);
                        initValidatedProductIdx = idxASelectionner - 1; produitDejaResoluPourCetteSession = true;
                        String quoi = matchIdxF > 0 ? "produit du ticket (\"" + produitDeepLinkPourCache + "\")"
                                : propaneIdxF > 0 ? "Propane" : "dernier ticket connu";
                        if (txtLive != null) txtLive.setText("✅ Produit — " + quoi + " — produit " + idxASelectionner);
                        LogBus.api(node, "[PRODUIT-CACHE] sélection auto (depuis cache existant) — produit="
                                + idxASelectionner + " (" + (matchIdxF > 0 ? "correspondance texte deep link"
                                : propaneIdxF > 0 ? "repli propane" : "repli dernier ticket connu (lastResultJson ou delivery_summary)") + ")");
                    } else if (!cur.isEmpty()) {
                        LogBus.api(node, "[PRODUIT-CACHE] rien trouvé (idxASelectionner=" + idxASelectionner
                                + ") — cur non vide conservé tel quel: \"" + cur + "\"");
                        spnProduct.setText(cur, false);
                    } else {
                        LogBus.api(node, "[PRODUIT-CACHE] rien trouvé (idxASelectionner=" + idxASelectionner
                                + ") — cur vide — aucune sélection appliquée");
                    }
                });
            } catch (Exception e) {
                android.util.Log.w("RegisterTabFragment", "applierDescriptions ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(node, "RegisterTabFragment.applierDescriptions", e); } catch (Exception ignored) {}
            }
        });
    }

    private double parseDisplayNet() {
        try {
            if (txtQtyNet == null) return 0.0;
            return Double.parseDouble(txtQtyNet.getText().toString().replace("NET: ", "").trim());
        } catch (Exception e) { return 0.0; }
    }

    private double parseDisplayGross() {
        try {
            if (txtQtyGross == null) return 0.0;
            return Double.parseDouble(txtQtyGross.getText().toString().replace("GROSS: ", "").trim());
        } catch (Exception e) { return 0.0; }
    }
    private static final double POST_DELIVERY_LEAK_THRESHOLD_L = 0.5;
    private static final long   POST_DELIVERY_POLL_INTERVAL_MS = 5_000;
    private volatile boolean    postDeliveryPollActive = false;
    private volatile boolean    bypassDeliveryDialog   = false; // true quand lancé depuis FSM

    private void demarrerPollPostLivraison(double netRef, double grossRef, String ticketNo) {
        if (postDeliveryPollActive) return;
        postDeliveryPollActive = true;
        // 📝 NOTE POUR AMÉLIORATION FUTURE (11 août 2026, demande Paul —
        // "on s'en tient aux paires, la fuite sera intéressant, ajoute-le
        // dans le code comme amélioration") — [POST-LIVRAISON] Poll
        // demarré existe DÉJÀ comme marqueur de début, mais n'est
        // actuellement PAS relié à [FUITE-VANNE] (qui ne se logue que
        // lors d'un vrai incident, sans référencer ce début). Idée
        // validée : même principe que [CONNEXION]/[DÉCONNEXION] —
        //   1) Retenir l'horodatage de CE début (déjà loggé ici) dans un
        //      champ dédié (ex. lastPostLivraisonStartTs).
        //   2) Si [FUITE-VANNE] se déclenche (voir arreterPollPostLivraison()
        //      / le point d'incident plus bas dans ce fichier), référencer
        //      ce début — "détecté après Xs de surveillance".
        //   3) Ajouter aussi un marqueur de FIN propre quand la surveillance
        //      se termine SANS incident (actuellement arreterPollPostLivraison()
        //      remet juste le drapeau à false, sans jamais logger la fin) —
        //      pour voir que la surveillance a bien tourné même quand rien
        //      n'est trouvé, pas seulement les incidents isolés.
        LogBus.api(node, "[POST-LIVRAISON] Poll demarré netRef=" + netRef + "L ticket=" + ticketNo);
        Runnable pollRunnable = new Runnable() {
            @Override public void run() {
                if (!postDeliveryPollActive || !isAdded() || getView() == null) return;
                if (controller == null) { postDeliveryPollActive = false; return; }
                DeliveryState st = controller.getState();
                if (st == DeliveryState.RUNNING_FLOWING || st == DeliveryState.RUNNING_PAUSED
                        || st == DeliveryState.PRESTART  || st == DeliveryState.ENDING) {
                    postDeliveryPollActive = false;
                    return;
                }
                safeBg(() -> {
                    double netCourant = -1.0, grossCourant = -1.0;
                    try {
                        if (controller != null) {
                            double[] hw = controller.readNetGrossFromHardware();
                            netCourant   = hw[0];
                            grossCourant = hw[1];
                        }
                    } catch (Exception ignored) {}
                    final double fNet = netCourant, fGross = grossCourant;
                    ui.post(() -> {
                        if (!postDeliveryPollActive || !isAdded() || getView() == null) return;
                        if (fNet < 0) { ui.postDelayed(this, POST_DELIVERY_POLL_INTERVAL_MS); return; }
                        double delta = fNet - netRef;
                        if (delta >= POST_DELIVERY_LEAK_THRESHOLD_L) {
                            postDeliveryPollActive = false;
                            afficherAlerteVanneOuverte(netRef, fNet, grossRef, fGross, ticketNo, delta);
                            return;
                        }
                        ui.postDelayed(this, POST_DELIVERY_POLL_INTERVAL_MS);
                    });
                });
            }
        };
        ui.postDelayed(pollRunnable, POST_DELIVERY_POLL_INTERVAL_MS);
    }

    private void arreterPollPostLivraison() { postDeliveryPollActive = false; }

    private void afficherAlerteVanneOuverte(double netRef, double netCourant,
            double grossRef, double grossCourant, String ticketNo, double delta) {
        if (!isAdded() || getView() == null) return;
        String msg;
        try {
            com.pa.lcr.lcp.LcpLink link = null;
            if (controller != null) {
                try { link = (com.pa.lcr.lcp.LcpLink) controller.getLink(); } catch (Exception ignored) {}
            }
            msg = (link != null)
                ? link.getLeakAlertMessage(ticketNo, netRef, netCourant, delta)
                : "Volume detecte apres arret ticket=" + ticketNo;
        } catch (Exception e) { msg = "Volume detecte apres arret ticket=" + ticketNo; }
        new android.app.AlertDialog.Builder(requireContext())
            .setTitle("Vanne encore ouverte ?")
            .setMessage(msg)
            .setCancelable(false)
            .setPositiveButton("Terminer avec volumes reels", (d, w) ->
                terminerPostLivraisonAvecVolumesReels(netCourant, grossCourant, ticketNo))
            .setNegativeButton("J'ai avise le repartiteur", (d, w) ->
                logFuiteVanneDataverse(netRef, netCourant, grossRef, grossCourant, ticketNo, delta))
            .show();
    }

    private void terminerPostLivraisonAvecVolumesReels(double netFinal, double grossFinal,
            String ticketNoOriginal) {
        if (controller == null) return;
        safeBg(() -> {
            try {
                double netRef   = controller.netAtDeliveryEnd;
                double grossRef = controller.grossAtDeliveryEnd;
                double delta    = netFinal - netRef;
                String woNum = "", saleNo = "", serialId = "";
                try {
                    String last = com.pa.lcrdemo.DeepLinkHandler.lastResultJson;
                    if (last != null) {
                        org.json.JSONObject j = new org.json.JSONObject(last);
                        woNum = j.optString("wonum", "");
                        org.json.JSONObject payload = j.optJSONObject("payload");
                        if (payload != null) {
                            org.json.JSONObject result = payload.optJSONObject("result");
                            if (result != null) {
                                saleNo   = result.optString("sale_no",   "");
                                serialId = result.optString("serial_id", "");
                            }
                        }
                    }
                } catch (Exception ignored) {}
                int cols = 30;
                String sep = "=".repeat(cols), dashs = "-".repeat(cols);
                java.util.List<String> lignes = new java.util.ArrayList<>();
                lignes.add(sep);
                lignes.add(center("INCIDENT VANNE", cols));
                lignes.add(sep);
                lignes.add("WO :" + woNum);
                lignes.add("Tkt:" + ticketNoOriginal);
                lignes.add("Ser:" + serialId);
                lignes.add(dashs);
                lignes.add(String.format(java.util.Locale.ROOT, "NET ref:%.3fL", netRef));
                lignes.add(String.format(java.util.Locale.ROOT, "NET fin:%.3fL", netFinal));
                lignes.add(String.format(java.util.Locale.ROOT, "GROSS : %.3fL", grossFinal));
                lignes.add(String.format(java.util.Locale.ROOT, "DELTA :+%.3fL", delta));
                lignes.add(dashs);
                lignes.add("FUITE POST-PRESET");
                lignes.add(new java.text.SimpleDateFormat("dd/MM HH:mm:ss",
                    java.util.Locale.ROOT).format(new java.util.Date()));
                lignes.add(sep);
                lignes.add("");
                if (tabTransportKey != null)
                    MediaTransportManager.get(requireContext())
                        .activateExclusive(tabTransportKey, "POST_LIVRAISON_PRINT");
                for (String ligne : lignes) {
                    try { controller.api_printTextLine(ligne); Thread.sleep(150); }
                    catch (Exception e) { LogBus.api(node, "[POST-LIVRAISON] ERR: " + safeMsg(e)); }
                }
                try {
                    android.content.ContentValues cv = new android.content.ContentValues();
                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_WO_NUM,        woNum);
                    // ✅ AJOUTÉ (26 août 2026, demande Paul — "si on a le
                    // delivery-uid on devrait aussi avoir le wo guid") —
                    // currentWoIdGuid est déjà maintenu au niveau de la
                    // classe pour ce tab, réutilisé ici.
                    if (currentWoIdGuid != null && !currentWoIdGuid.isEmpty()) {
                        cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_WO_ID_GUID, currentWoIdGuid);
                    }
                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TICKET_NO,     ticketNoOriginal);
                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TICKET_NO_REF, ticketNoOriginal);
                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_NET_L,         netFinal);
                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_GROSS_L,       grossFinal);
                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_DELTA_NET_L,   delta);
                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_DELTA_GROSS_L, grossFinal - grossRef);
                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_TYPE,
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.TYPE_FUITE_VANNE);
                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SOURCE,        "FUITE_VANNE");
                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_STOP_TYPE,     "INCIDENT");
                    cv.put(com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.COL_SYNC_STATUS,
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING);
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb dbFuite =
                        new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                    try {
                        dbFuite.insertDelivery(cv);
                    } finally {
                        try { dbFuite.close(); } catch (Exception ignored) {}
                    }
                } catch (Exception e) { LogBus.api(node, "[POST-LIVRAISON] ERR DB: " + safeMsg(e)); }
                ui.post(() -> {
                    if (!isAdded() || getView() == null) return;
                    android.widget.Toast.makeText(requireContext(),
                        "Incident enregistre et ticket imprime", android.widget.Toast.LENGTH_SHORT).show();
                });
            } catch (Exception e) { LogBus.api(node, "[POST-LIVRAISON] ERR: " + e.getMessage()); }
        });
    }

    private void logFuiteVanneDataverse(double netRef, double netFinal,
            double grossRef, double grossFinal, String ticketNo, double delta) {
        LogBus.api(node, "[FUITE-VANNE] ticket=" + ticketNo + " delta=" + delta + "L INCIDENT");
    }



    // ✅ Afficher le cumul WO à droite du live — lecture depuis LcrDeliveryStatusDb
    private void rafraichirCumulWo() { rafraichirCumulWo(false); }

    /**
     * @param force true = ignore l'anti-rebond de 2 s et le saut pendant une livraison active. Utilisé quand le WO
     *              vient de changer (3 nov 2026, demande Paul : le total net doit suivre la livraison actuelle,
     *              jamais des données passées).
     */
    private void rafraichirCumulWo(boolean force) {
        if (currentWoNum == null || currentWoNum.isEmpty()) {
            LogBus.apiUntilChanged(node, "CUMUL-WO.vide", "[CUMUL-WO] appelée mais currentWoNum vide — skip");
            // Ne pas cacher le panel — il doit toujours etre visible
            return;
        }
        // ✅ FIX CRITIQUE (11 août 2026, demande Paul — "j'ai toujours le
        // lag, trouve l'erreur") — cette méthode n'avait AUCUN anti-rebond,
        // appelée depuis 7 endroits séparés (dont au moins un
        // self-perpétuant, onTabMediaStatusChanged) — chaque appel refait
        // un vrai scan BD complet (getAllForWo), répété plusieurs fois
        // d'affilée sans rien entre les deux, confirmé dans le log. Même
        // principe que le throttle déjà appliqué à
        // checkPendingDeliveryForThisRegister() et rechercherWoDepuisRegistre()
        // aujourd'hui : anti-rebond de 2s + saut complet pendant une
        // livraison active (RUNNING_FLOWING/RUNNING_PAUSED — le panel de
        // cumul n'a aucune raison de se rafraîchir en boucle pendant que
        // le vrai sondage live devrait avoir la priorité).
        if (controller != null && !force) {
            DeliveryState stCumul = controller.getState();
            // ✅ ÉLARGI (12 août 2026, même principe que les correctifs
            // d'aujourd'hui sur connectThisRegister) — couvre maintenant
            // toute la fenêtre active d'une livraison (PRESTART/STARTING
            // inclus), pas seulement RUNNING_FLOWING/RUNNING_PAUSED.
            if (stCumul == DeliveryState.PRESTART || stCumul == DeliveryState.STARTING
                    || stCumul == DeliveryState.RUNNING_FLOWING || stCumul == DeliveryState.RUNNING_PAUSED
                    || stCumul == DeliveryState.ENDING) {
                return;
            }
        }
        long nowCumul = System.currentTimeMillis();
        if (!force && nowCumul - lastCumulWoRefreshMs < 2000) return;
        lastCumulWoRefreshMs = nowCumul;
        final String wo = currentWoNum;
        LogBus.apiUntilChanged(node, "CUMUL-WO.recherche", "[CUMUL-WO] recherche pour wo=" + wo);
        safeBg(() -> {
            double totalNet = 0, totalGross = 0;
            int count = 0;
            try {
                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb db =
                    new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                java.util.List<com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow> rows;
                try {
                    rows = db.getAllForWo(wo);
                } finally {
                    try { db.close(); } catch (Exception ignored) {}
                }
                LogBus.apiUntilChanged(node, "CUMUL-WO.retour", "[CUMUL-WO] getAllForWo(" + wo + ") a retourné " + rows.size() + " ligne(s)");
                for (com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow r : rows) {
                    // La livraison EN COURS (ligne filet RUNNING_FLOWING) n'est pas « déjà livrée ».
                    if (!"ANNULATION".equals(r.type) && r.netL > 0 && !"RUNNING_FLOWING".equals(r.stopType)) {
                        totalNet   += r.netL;
                        totalGross += r.grossL;
                        count++;
                    }
                }
            } catch (Exception e) {
                LogBus.api(node, "[CUMUL-WO] ERR: " + safeMsg(e));
            }
            final double fNet = totalNet, fGross = totalGross;
            final int fCount = count;
            ui.post(() -> {
                if (!isAdded() || getView() == null || panelWoCumul == null) {
                    LogBus.api(node, "[CUMUL-WO] UI non prête (isAdded/getView/panelWoCumul) — mise à jour ignorée");
                    return;
                }
                // Le WO a changé pendant la lecture BD : ce résultat est périmé, ne jamais l'afficher.
                if (!wo.equals(currentWoNum)) {
                    LogBus.api(node, "[CUMUL-WO] résultat périmé (wo lu=" + wo + ", wo courant=" + currentWoNum + ") — ignoré");
                    return;
                }
                // Toujours afficher panelWoCumul — même si 0 livraisons
                panelWoCumul.setVisibility(android.view.View.VISIBLE);
                if (txtWoCumulNet != null)
                    txtWoCumulNet.setText(String.format(java.util.Locale.ROOT,
                        "Total NET: %.1f L", fNet));
                if (txtWoCumulGross != null)
                    txtWoCumulGross.setText(String.format(java.util.Locale.ROOT,
                        "Total GROSS: %.1f L", fGross));
                if (txtWoCumulCount != null)
                    txtWoCumulCount.setText(fCount > 0
                        ? fCount + " livraison" + (fCount > 1 ? "s" : "")
                        : "Aucune livraison");
            });
        });
    }


    // ✅ Chercher le WO depuis le ticket_no courant du registre
    // Utilisé quand on arrive dans l'APK sans deep link FSM
    // Le deep link a toujours précédence — appelé seulement si currentWoNum est vide
    // ✅ delivery_uid n'est pas stocké tel quel dans LcrDeliveryStatusDb —
    // il se reconstruit toujours de la même façon que dans DeliveryController
    // (numero_livraison + "-" + ticketNo). Permet de valider Field Service
    // Mobile vs l'APK pour ce même WO si une synchronisation a été manquée.
    //
    // TODO AMÉLIORATION FUTURE (discuté le 22 juillet 2026) :
    // Actuellement, la validation Field Service Mobile vs APK est VISUELLE
    // uniquement — le chauffeur compare les delivery_uid affichés ici avec ce
    // qu'il voit dans Field Service Mobile, à l'œil. Amélioration envisagée :
    // interroger Dataverse directement (via MSAL, même mécanisme que
    // patchDataverse) pour comparer automatiquement les enregistrements
    // filgo_lcr_delivery_statuses (ou table équivalente) côté serveur avec
    // LcrDeliveryStatusDb côté local, et signaler explicitement les écarts
    // (livraison locale non synchronisée, ticket manquant côté Dataverse, etc.)
    // au lieu de compter sur une comparaison manuelle. Pas encore implémenté —
    // en attente de confirmation du besoin exact avec Paul.
    private void rechercherWoDepuisRegistre() {
        if (controller == null) return;
        // ✅ FIX CRITIQUE (11 août 2026, demande Paul — "dès que j'ai le
        // live RUNNING_FLOWING, il a la priorité sur tout le tab, il ne
        // devrait pas avoir rien d'autres") — pendant une livraison
        // ACTIVEMENT en train de couler, la détection de WO n'a plus
        // aucune raison de tourner (elle ne sert qu'à démarrer une
        // NOUVELLE livraison) — mais rien ne l'empêchait de se déclencher
        // quand même et d'entrer en compétition avec le sondage live
        // net/gross pour le même verrou partagé, causant exactement le lag
        // observé une fois le flow démarré.
        DeliveryState stActuel = controller.getState();
        // ✅ ÉLARGI (12 août 2026, même principe) — couvre maintenant toute
        // la fenêtre active, pas seulement RUNNING_FLOWING/RUNNING_PAUSED.
        if (stActuel == DeliveryState.PRESTART || stActuel == DeliveryState.STARTING
                || stActuel == DeliveryState.RUNNING_FLOWING || stActuel == DeliveryState.RUNNING_PAUSED
                || stActuel == DeliveryState.ENDING) {
            return;
        }
        // ✅ AJOUTÉ (13 août 2026, demande Paul — "juste une fois est
        // suffisant si on revient avec l'information") — onResume() (1200ms)
        // ET onTabActivated() (3500ms) programment toutes les deux cet
        // appel à l'ouverture du tab. Sans garde temporelle, les deux
        // refaisaient la lecture registre complète (api_registerValidate,
        // 5 lectures) à 2.3s d'écart pour arriver la plupart du temps à la
        // même conclusion — le ticket_no n'a pas pu changer entre les deux
        // si aucune livraison n'a démarré. Anti-rebond simple, même
        // principe que lastCheckPendingMs plus haut.
        long nowWo = System.currentTimeMillis();
        if (nowWo - lastWoLookupMs < 2500) return;
        lastWoLookupMs = nowWo;
        safeBg(() -> {
            try {
                // ✅ FIX MAJEUR : api_tickSnapshot() ne contient JAMAIS de champ
                // "ticket_no" (buildTickJsonSnapshot() expose seulement seq/net/gross/
                // devStatus/prnStatus/delStatus/delCode/state/jobId — jamais ticket_no).
                // optString("ticket_no", "") retournait donc TOUJOURS "" et cette
                // méthode sortait silencieusement ici à chaque appel, depuis le tout
                // début — c'est pour ça que [WO-DETECT] n'est jamais apparu dans aucun
                // log de toute la session. api_registerValidate() est la bonne méthode :
                // elle met toujours ticket_no dans son JSON, peu importe le résultat.
                // ✅ CORRIGÉ (9 sept 2026, demande Paul — socle USB-C
                // physiquement fragile, tantôt présent tantôt non) —
                // trouvé, avec certitude : controller (le champ du
                // fragment) n'était jamais vérifié avant cet appel,
                // pourtant il devient null exactement au moment où la
                // connexion tombe — confirmé par un vrai
                // NullPointerException en conditions réelles pendant une
                // instabilité de connexion. Sort proprement si la
                // connexion n'est pas là au moment précis de cette
                // vérification périodique — sera retentée au prochain
                // appel (2.5s plus tard).
                DeliveryController controllerLocal = controller;
                if (controllerLocal == null) return;
                ApiResult snap = controllerLocal.api_registerValidate(null, null, null, null, null);
                if (snap == null || snap.data == null) return;
                String ticketNo = snap.data.optString("ticket_no", "");
                if (ticketNo.isEmpty()) return;
                // ✅ FIX CRITIQUE (11 août 2026, demande Paul — "j'ai
                // plusieurs lignes qui sont inutiles si j'ai déjà mon
                // wo-detect, on a une boucle sans fin de status") — trouvé
                // via logcat : une fois delivery_uid reconstruit avec
                // succès (via lastUidReconstructedForTicket/Value, déjà
                // suivis ailleurs), cette méthode continuait quand même à
                // relancer toute la cascade DB→Dataverse (appel réseau!)
                // →backup, à CHAQUE cycle de statut (~2s), pour rien —
                // triggerWoDetectionThrottled() ne limite que par le TEMPS,
                // jamais par "est-ce déjà résolu". Corrigé ici, à la
                // source, pour protéger tous les appelants d'un coup.
                if (ticketNo.equals(lastUidReconstructedForTicket) && lastUidReconstructedValue != null) {
                    return; // déjà résolu pour ce ticket précis — rien à refaire
                }
                // ✅ (ajouté 3 août 2026) — cascade complète toujours autorisée ici
                // (appel explicite/throttlé à 2s), mais isolée sur remoteSearchExecutor,
                // jamais sur bg (voir commentaire sur le champ remoteSearchExecutor).
                // ✅ FIX (13 août 2026, même raison que DeepLinkHandler.safeExecute) —
                // remoteSearchExecutor fait une vraie recherche Dataverse (réseau),
                // et se ferme dans onDestroyView() — même risque de plantage que
                // btExec si le Fragment se détruit pendant que cette recherche est
                // en vol.
                try {
                    remoteSearchExecutor.execute(() -> lookupWoForTicket(ticketNo, true));
                } catch (java.util.concurrent.RejectedExecutionException rex) {
                    android.util.Log.w("RegisterTabFragment", "WO-DETECT: remoteSearchExecutor déjà fermé — recherche abandonnée proprement");
                }
            } catch (Exception e) {
                LogBus.api(node, "[WO-DETECT] ERR: " + safeMsg(e));
            }
        });
    }

    /**
     * ✅ Recherche du WO + rafraîchissement du cumul à partir d'un ticket_no déjà
     * connu — appelée à la fois par rechercherWoDepuisRegistre() (poll explicite via
     * api_registerValidate) ET par onTicketInfo() (push déjà fiable du contrôleur via
     * requestStatus()). onTicketInfo étant le mécanisme qui affiche déjà le ticket
     * avec succès dans le tab, la brancher ici aussi rend la détection du WO/cumul
     * beaucoup plus robuste, sans dépendre uniquement du polling explicite.
     * Doit être appelée depuis un thread d'arrière-plan (fait des requêtes SQLite).
     */
    /**
     * Tentative de récupération d'une livraison sur Dataverse par ticket_no + serial_id + lcrnode,
     * quand elle n'existe pas (encore) localement. Best-effort : MSAL silent avec timeout 8s
     * (même pattern que le push Dataverse existant plus bas dans ce fichier) — si le token
     * échoue (offline, pas de compte, etc.), retourne simplement null sans bloquer le flux.
     * Doit être appelée depuis un thread d'arrière-plan (bloquant réseau + SQLite).
     */
    /**
     * (Demandé 31 juillet 2026) Après Status(B) ou sur demande explicite : si le ticket
     * actuellement affiché par le registre n'a PAS de détail de livraison local (BD vide
     * pour ce ticket, ou #delivery-uid/#wo manquant), avertit l'utilisateur ET tente
     * automatiquement un pull Dataverse — sans attendre le prochain poll de
     * rechercherWoDepuisRegistre() (qui peut prendre jusqu'à 800ms, et surtout qui
     * n'agit que si le ticket n'a jamais encore été "verrouillé" via lastTicketDetected).
     * Doit être appelée depuis un thread d'arrière-plan.
     */
    private static final String LOGCAT_TAG = "WO-DETECT";

    private void checkAndPullMissingDeliveryDetail(String reason) {
        android.util.Log.i(LOGCAT_TAG, "[" + reason + "] checkAndPullMissingDeliveryDetail: appelé, controller="
                + (controller == null ? "null" : "OK"));
        DeliveryController controllerLocal2 = controller;
        if (controllerLocal2 == null) return;
        try {
            ApiResult snap = controllerLocal2.api_registerValidate(null, null, null, null, null);
            String snapTicket = (snap != null && snap.data != null) ? snap.data.optString("ticket_no", "") : null;
            android.util.Log.i(LOGCAT_TAG, "[" + reason + "] api_registerValidate: snap="
                    + (snap == null ? "null" : "OK") + " ticket_no=" + snapTicket);
            if (snap == null || snap.data == null) return;
            String ticketNo = snap.data.optString("ticket_no", "");
            if (ticketNo.isEmpty()) {
                android.util.Log.i(LOGCAT_TAG, "[" + reason + "] aucun ticket actif sur le registre — rien à vérifier");
                return;
            }

            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb db =
                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow row;
            try {
                row = db.getByTicketNo(ticketNo);
            } finally {
                try { db.close(); } catch (Exception ignored) {}
            }

            boolean missing = (row == null)
                    || row.woNum == null || row.woNum.isEmpty()
                    || row.woIdGuid == null || row.woIdGuid.isEmpty();
            android.util.Log.i(LOGCAT_TAG, "[" + reason + "] ticket=" + ticketNo + " — ligne locale="
                    + (row == null ? "absente" : ("wo=" + row.woNum + " woIdGuid=" + row.woIdGuid))
                    + " missing=" + missing);
            if (!missing) return; // détail déjà présent localement — rien à faire

            // ✅ (fix 31 juillet 2026) : ne retente pas le pull Dataverse (donc pas de
            // nouvelle demande MSAL) pour ce même ticket avant MISSING_DETAIL_COOLDOWN_MS —
            // évite le spam de tokens à chaque activation/réactivation d'onglet.
            long now = System.currentTimeMillis();
            if (ticketNo.equals(lastMissingDetailAttemptTicket)
                    && (now - lastMissingDetailAttemptTs) < MISSING_DETAIL_COOLDOWN_MS) {
                android.util.Log.i(LOGCAT_TAG, "[" + reason + "] ticket=" + ticketNo
                        + " — cooldown actif (" + (MISSING_DETAIL_COOLDOWN_MS - (now - lastMissingDetailAttemptTs)) / 1000
                        + "s restantes), pas de nouvelle tentative");
                return;
            }
            lastMissingDetailAttemptTicket = ticketNo;
            lastMissingDetailAttemptTs = now;

            android.util.Log.i(LOGCAT_TAG, "[" + reason + "] ticket=" + ticketNo
                    + " — BD vide/incomplète, lancement tryPullDeliveryFromDataverse()");
            LogBus.api(node, "[" + reason + "] ticket=" + ticketNo
                    + " — BD vide/incomplète (pas de #delivery-uid), tentative Dataverse");
            ui.post(() -> {
                try {
                    Toast.makeText(requireContext(),
                        "Aucune donnée locale pour ce ticket — tentative Dataverse...",
                        Toast.LENGTH_SHORT).show();
                } catch (Exception ignored) {}
            });

            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow pulled =
                    tryPullDeliveryFromDataverse(ticketNo);

            android.util.Log.i(LOGCAT_TAG, "[" + reason + "] ticket=" + ticketNo
                    + " — résultat tryPullDeliveryFromDataverse: "
                    + (pulled == null ? "null (échec)" : ("wo=" + pulled.woNum)));

            if (pulled != null && pulled.woNum != null && !pulled.woNum.isEmpty()) {
                // Permet à lookupWoForTicket() normal de reprendre la main proprement
                // (rafraîchit currentWoNum/currentWoIdGuid/UI comme d'habitude).
                lastTicketDetected = "";
                final String fWo = pulled.woNum;
                ui.post(() -> {
                    try {
                        Toast.makeText(requireContext(),
                            "Livraison récupérée depuis Dataverse (WO " + fWo + ")",
                            Toast.LENGTH_SHORT).show();
                    } catch (Exception ignored) {}
                });
                lookupWoForTicket(ticketNo);
            } else {
                ui.post(() -> {
                    try {
                        Toast.makeText(requireContext(),
                            "Aucune donnée trouvée (local + Dataverse) pour ce ticket.",
                            Toast.LENGTH_SHORT).show();
                    } catch (Exception ignored) {}
                });
            }
        } catch (Exception e) {
            LogBus.api(node, "[" + reason + "] checkAndPullMissingDeliveryDetail ERR: " + safeMsg(e));
            android.util.Log.e(LOGCAT_TAG, "[" + reason + "] checkAndPullMissingDeliveryDetail EXCEPTION", e);
        }
    }

    private com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow tryPullDeliveryFromDataverse(String ticketNo) {
        final String serialId = (serialFromArgs != null && !serialFromArgs.trim().isEmpty())
                ? serialFromArgs.trim() : null;
        android.util.Log.i(LOGCAT_TAG, "tryPullDeliveryFromDataverse: ticket=" + ticketNo
                + " serialFromArgs=" + serialId + " node=" + node);
        if (serialId == null) {
            LogBus.api(node, "[WO-DETECT] pull Dataverse annulé — serial_id inconnu pour ce fragment");
            android.util.Log.w(LOGCAT_TAG, "tryPullDeliveryFromDataverse: ANNULÉ — serialFromArgs est null pour ce fragment");
            return null;
        }

        try {
            // ✅ (fix 31 juillet 2026, demande Paul) : verrou global — garantit qu'aucune
            // opération MSAL (celle-ci ou toute autre dans l'app, ex: le push existant)
            // ne tourne jamais en parallèle d'une autre, où que ce soit.
            com.pa.lcrdemo.auth.MsalTokenProvider.MSAL_SERIAL_LOCK.acquire();
            try {
            com.pa.lcrdemo.auth.MsalTokenProvider msal =
                new com.pa.lcrdemo.auth.MsalTokenProvider(requireContext());
            final String[] tokenHolder = {null};
            final java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(1);
            msal.init(new com.pa.lcrdemo.auth.MsalTokenProvider.InitCallback() {
                @Override public void onReady() {
                    msal.acquireTokenSilentFromWorker(
                        new com.pa.lcrdemo.auth.MsalTokenProvider.TokenCallback() {
                            @Override public void onSuccess(String token) {
                                tokenHolder[0] = token;
                                android.util.Log.i(LOGCAT_TAG, "tryPullDeliveryFromDataverse: token MSAL obtenu (silent)");
                                latch.countDown();
                            }
                            @Override public void onError(Exception e) {
                                LogBus.api(node, "[WO-DETECT] pull Dataverse — token silent ERR: " + safeMsg(e));
                                android.util.Log.w(LOGCAT_TAG, "tryPullDeliveryFromDataverse: token silent ERR", e);
                                latch.countDown();
                            }
                        });
                }
                @Override public void onError(Exception e) {
                    LogBus.api(node, "[WO-DETECT] pull Dataverse — MSAL init ERR: " + safeMsg(e));
                    android.util.Log.w(LOGCAT_TAG, "tryPullDeliveryFromDataverse: MSAL init ERR", e);
                    latch.countDown();
                }
            });
            latch.await(8, java.util.concurrent.TimeUnit.SECONDS);

            if (tokenHolder[0] == null) {
                LogBus.api(node, "[WO-DETECT] pull Dataverse annulé — pas de token (offline ou non connecté)");
                android.util.Log.w(LOGCAT_TAG, "tryPullDeliveryFromDataverse: ANNULÉ — aucun token après 8s (offline, pas de compte, ou init/silent en échec)");
                return null;
            }

            boolean found = com.pa.lcrdemo.dataverse.LcrDeliverySync.pullDeliveryByTicket(
                    requireContext(), tokenHolder[0], serialId, node, ticketNo);
            android.util.Log.i(LOGCAT_TAG, "tryPullDeliveryFromDataverse: pullDeliveryByTicket found=" + found
                    + " (serial=" + serialId + " lcrnode=" + node + " ticket=" + ticketNo + ")");
            if (!found) return null;

            // Relit la ligne locale (maintenant upsertée) pour connaître le #wo résolu
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb db2 =
                new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
            com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow resolved;
            try {
                resolved = db2.getByTicketNo(ticketNo);
            } finally {
                try { db2.close(); } catch (Exception ignored) {}
            }

            // ✅ (demandé 31 juillet 2026) : un ticket ne donne qu'UNE transaction — mais
            // plusieurs transactions peuvent partager le même #wo (chaque impression du
            // registre génère un nouveau ticket_no). Rapatrie TOUTES les transactions de
            // ce #wo pour ce #série, pas seulement celle du ticket demandé.
            if (resolved != null && resolved.woNum != null && !resolved.woNum.isEmpty()) {
                try {
                    int n = com.pa.lcrdemo.dataverse.LcrDeliverySync.pullAllDeliveriesForWorkOrder(
                            requireContext(), tokenHolder[0], resolved.woNum, serialId);
                    LogBus.api(node, "[WO-DETECT] wo=" + resolved.woNum + " — " + n
                            + " transaction(s) au total rapatriée(s) depuis Dataverse");
                } catch (Exception e) {
                    LogBus.api(node, "[WO-DETECT] pullAllDeliveriesForWorkOrder ERR: " + safeMsg(e));
                }
            }

            // ✅ (demandé 31 juillet 2026) : au-delà d'un même #wo, rapatrie aussi les
            // AUTRES arrêts de la même journée pour ce registre (#série) — utile quand la
            // tournée du jour comporte plusieurs #wo différents sur le même registre.
            // Ancre de date = start_utc de la livraison déjà résolue (jamais devinée).
            if (resolved != null && resolved.startUtc != null && !resolved.startUtc.isEmpty()) {
                try {
                    int n = com.pa.lcrdemo.dataverse.LcrDeliverySync.pullAllDeliveriesForDay(
                            requireContext(), tokenHolder[0], serialId, resolved.startUtc);
                    LogBus.api(node, "[WO-DETECT] jour=" + resolved.startUtc.substring(0, Math.min(10, resolved.startUtc.length()))
                            + " — " + n + " livraison(s) de la journée rapatriée(s) pour serial=" + serialId);
                } catch (Exception e) {
                    LogBus.api(node, "[WO-DETECT] pullAllDeliveriesForDay ERR: " + safeMsg(e));
                }
            } else {
                LogBus.api(node, "[WO-DETECT] pull journée sauté — start_utc inconnu pour ce ticket");
            }

            return resolved;
            } finally {
                com.pa.lcrdemo.auth.MsalTokenProvider.MSAL_SERIAL_LOCK.release();
            } // fin verrou MSAL_SERIAL_LOCK
        } catch (Exception e) {
            LogBus.api(node, "[WO-DETECT] pull Dataverse ERR: " + safeMsg(e));
            return null;
        }
    }

    private void lookupWoForTicket(String ticketNo) {
        lookupWoForTicket(ticketNo, true);
    }

    /**
     * @param allowFullSearch si false, s'arrête après la recherche locale (étape 1) —
     *                        n'exécute JAMAIS les étapes 2 (Dataverse) et 3 (backup local).
     *                        (ajouté 3 août 2026, demande Paul suite aux ratés de démarrage
     *                        de livraison / RUNNING_FLOWING qui n'affichait pas) — onTicketInfo()
     *                        est déclenché en continu par le polling live du registre (toutes
     *                        les ~100-800ms pendant une livraison active). Avant ce fix, CHAQUE
     *                        déclenchement relançait la cascade complète (appel réseau Dataverse
     *                        + scan de fichiers backup) dès qu'un ticket restait "introuvable"
     *                        ne serait-ce que quelques secondes — martelant le thread unique
     *                        partagé (bg) avec des opérations réseau/IO répétées, au détriment
     *                        des autres tâches en file sur ce même thread (dont l'affichage de
     *                        RUNNING_FLOWING et la visibilité de btnRetourWO). La recherche
     *                        complète est désormais réservée à l'entrée sur le tab et au clic
     *                        explicite Status(B) — voir fullTicketSearchArmed.
     */
    private void lookupWoForTicket(String ticketNo, boolean allowFullSearch) {
        if (ticketNo == null || ticketNo.isEmpty()) return;
        // ✅ CORRIGÉ (2 sept 2026, demande Paul — "j'ai eu le message de
        // filgo-registre a planté") — trouvé, confirmé par vrai crash log
        // (FATAL EXCEPTION, requireContext() sur fragment détaché,
        // Process tué SIG 9) : cette fonction tourne en arrière-plan
        // (thread pool, depuis rechercherWoDepuisRegistre) et peut
        // s'exécuter APRÈS que le fragment se soit détaché (recréation
        // d'activité) — requireContext() lançait alors une exception
        // fatale, non rattrapée, tuant tout le processus. Même garde
        // que tenterFinalisationLivraisonOrpheline (déjà protégée).
        if (!isAdded()) {
            android.util.Log.w("RegisterTabFragment",
                "lookupWoForTicket: fragment non attaché — abandon (évite le crash requireContext)");
            return;
        }
        // ✅ AJOUTÉ (26 août 2026, demande Paul — "j'ai encore du lag...
        // toutes l'info pour trouver la vraie raison") — trouvé, confirmé
        // par log réel : [WO-DETECT] se déclenchait pendant RUNNING_FLOWING,
        // sans aucun garde, appelée depuis onTicketInfo() à chaque mise à
        // jour de ticket (continue pendant une livraison active). Détecter
        // un WO ne sert qu'à démarrer une NOUVELLE livraison — aucune
        // raison de tourner pendant qu'une livraison coule déjà. Même
        // garde centralisé que partout ailleurs aujourd'hui.
        if (etatLivraisonActiveDetecte("lookupWoForTicket")) {
            return;
        }
        // ✅ Ne pas sortir juste parce que currentWoNum est déjà connu — vérifier
        // plutôt si CE ticket précis a déjà été traité. Si le registre est passé à
        // un nouveau ticket depuis, on doit re-détecter le nouveau WO.
        if (ticketNo.equals(lastTicketDetected)) return;
        // ✅ FIX (4 août 2026) — throttle sur les échecs répétés du MÊME ticket
        // (voir commentaire du champ lastFailedTicket). N'empêche pas les
        // nouvelles tentatives après le cooldown, ni un ticket DIFFÉRENT.
        if (ticketNo.equals(lastFailedTicket)
                && (System.currentTimeMillis() - lastFailedAttemptMs) < WO_DETECT_RETRY_COOLDOWN_MS) {
            return;
        }

        // ✅ (11 août 2026) — log "recherche dans DB" seulement à la
        // première tentative pour ce ticket précis — évite la répétition
        // de la même ligne à chaque retry silencieux en arrière-plan.
        // ✅ FIX CRITIQUE (11 août 2026, demande Paul — "on veut voir que
        // c'est traité, inutile de l'avoir 200 fois") — trouvé la vraie
        // cause : lastFailedTicket/lastFailedAttemptMs ne se marquaient
        // qu'APRÈS toute la cascade (DB+Dataverse+backup), jamais au
        // début. Si plusieurs appels arrivaient en rafale rapprochée
        // (ex. plusieurs événements UI quasi simultanés), chacun passait
        // le verrou de recul avant que le premier n'ait fini — produisant
        // la ligne "recherche dans DB" plusieurs fois d'affilée. Marqué
        // maintenant DÈS le début de la tentative, pas seulement après un
        // échec confirmé — bloque immédiatement tout appel concurrent pour
        // le même ticket pendant la fenêtre de recul.
        lastFailedTicket = ticketNo;
        lastFailedAttemptMs = System.currentTimeMillis();
        if (!ticketNo.equals(dernierTicketWoDetectLogue)) {
            LogBus.api(node, "[WO-DETECT] ticket=" + ticketNo + " — recherche dans DB");
            dernierTicketWoDetectLogue = ticketNo;
        }

        // Chercher ce ticket dans LcrDeliveryStatusDb
        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb db =
            new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow row;
        try {
            row = db.getByTicketNo(ticketNo);
        } finally {
            try { db.close(); } catch (Exception ignored) {}
        }
        // ✅ (ajouté 3 août 2026, fix boucle infinie signalé par Paul) — capturer si la
        // restauration backup a DÉJÀ été tentée pour ce ticket, peu importe si elle a
        // abouti à un woNum utilisable. Sans ce flag, chaque poll (toutes les 800ms)
        // relançait findLatestByTicketNo() + insertDelivery() indéfiniment dès que
        // row.woNum restait vide après restauration — dupliquant une nouvelle ligne
        // PENDING à chaque cycle.
        boolean backupDejaTente = row != null
            && "RESTORE_BACKUP".equals(row.source);

        if (row == null || row.woNum == null || row.woNum.isEmpty()) {
            if (!allowFullSearch) {
                // ✅ Déclenchement passif (onTicketInfo via polling live du registre) —
                // pas de recherche Dataverse/backup ici, seulement en local. Sinon chaque
                // cycle de poll relancerait un appel réseau + un scan de fichiers sur le
                // thread unique partagé (bg), au détriment de l'affichage RUNNING_FLOWING
                // et de btnRetourWO. La recherche complète se fera au prochain Status(B)
                // ou à la prochaine entrée sur le tab (voir fullTicketSearchArmed).
                return;
            }
            LogBus.api(node, "[WO-DETECT] ticket=" + ticketNo + " — pas dans DB, tentative Dataverse (online)");
            row = tryPullDeliveryFromDataverse(ticketNo);
            if (row == null || row.woNum == null || row.woNum.isEmpty()) {
                // ✅ (ajouté 3 août 2026, demande Paul) — étape 3 : ni local ni Dataverse
                // n'ont ce ticket. Avant d'abandonner, chercher un backup JSON local
                // (Téléchargements) pour ce ticket précis. S'il existe (potentiellement
                // plusieurs versions — on garde la plus récente par backup_ts), on le
                // réinsère en PENDING et on déclenche le service de sync existant pour
                // reconstruire l'enregistrement manquant dans Dataverse.
                //
                // ✅ SAUF si une restauration a déjà été tentée pour ce ticket (voir
                // backupDejaTente) — dans ce cas on ne réinsère jamais une deuxième fois,
                // qu'elle ait ou non produit un woNum valide. Le prochain push Dataverse
                // (service de sync existant, déjà déclenché à la tentative précédente)
                // reste seul responsable de compléter/corriger cette ligne.
                if (backupDejaTente) {
                    LogBus.api(node, "[WO-DETECT] ticket=" + ticketNo
                        + " — restauration backup déjà tentée, pas de nouvelle insertion, nouvel essai au prochain poll");
                    lastFailedTicket = ticketNo;
                    lastFailedAttemptMs = System.currentTimeMillis();
                    return;
                }

                LogBus.api(node, "[WO-DETECT] ticket=" + ticketNo + " — introuvable (local + Dataverse), recherche backup local");
                com.pa.lcr.lcp.storage.LocalDeliveryBackup.BackupMatch match =
                    com.pa.lcr.lcp.storage.LocalDeliveryBackup.findLatestByTicketNo(requireContext(), ticketNo);

                if (match != null) {
                    com.pa.lcr.lcp.storage.LcrDeliveryStatusDb db2 =
                        new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                    // ✅ CORRIGÉ (28 août 2026, même correctif) — le vrai
                    // sync_status du JSON est maintenant préservé par
                    // toContentValues() — vérifie ici avant de déclencher
                    // un envoi qui serait inutile si déjà SYNCED.
                    String syncStatusRestaure = match.json.optString("sync_status",
                        com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING);
                    try {
                        long localId = db2.insertDelivery(
                            com.pa.lcr.lcp.storage.LocalDeliveryBackup.toContentValues(match.json));
                        LogBus.api(node, "[WO-DETECT] ticket=" + ticketNo
                            + " — trouvé backup local (backup_ts=" + match.backupTs
                            + "), réinséré (id=" + localId + ", statut=" + syncStatusRestaure + ")"
                            + (com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING.equals(syncStatusRestaure)
                                ? ", reconstruction Dataverse déclenchée" : ", déjà synchronisé — rien à renvoyer"));
                        row = db2.getByTicketNo(ticketNo);
                    } finally {
                        try { db2.close(); } catch (Exception ignored) {}
                    }
                    if (com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.SYNC_PENDING.equals(syncStatusRestaure)) {
                    try {
                        com.pa.lcrdemo.dataverse.DeliverySyncScheduler.triggerNow(requireContext().getApplicationContext());
                    } catch (Exception e) {
                        LogBus.api(node, "[WO-DETECT] triggerNow ERR (non-bloquant): " + safeMsg(e));
                    }
                    }
                }

                if (row == null || row.woNum == null || row.woNum.isEmpty()) {
                    // ✅ FIX : ne PAS marquer lastTicketDetected ici — sinon un échec temporaire
                    // (token MSAL pas encore prêt, latence réseau, Dataverse pas encore à jour)
                    // bloque tout nouvel essai pour ce ticket, même si rechercherWoDepuisRegistre()
                    // repolle toutes les 800ms. On ne verrouille lastTicketDetected qu'après un
                    // SUCCÈS réel (voir plus bas), pour permettre les tentatives suivantes.
                    // ✅ (11 août 2026) — même principe : logué une seule
                    // fois par ticket, pas à chaque nouvel essai silencieux.
                    if (!ticketNo.equals(dernierTicketWoDetectLogue + ":echec")) {
                        LogBus.api(node, "[WO-DETECT] ticket=" + ticketNo + " — introuvable (local + Dataverse + backup), nouvel essai au prochain poll");
                        dernierTicketWoDetectLogue = ticketNo + ":echec";
                    }
                    lastFailedTicket = ticketNo;
                    lastFailedAttemptMs = System.currentTimeMillis();
                    return;
                }
                LogBus.api(node, "[WO-DETECT] ticket=" + ticketNo + " — reconstruit depuis backup local, wo=" + row.woNum);
            } else {
                LogBus.api(node, "[WO-DETECT] ticket=" + ticketNo + " — trouvé sur Dataverse, wo=" + row.woNum);
            }
        }

        // ✅ Recherche réussie (locale ou Dataverse) — on peut maintenant verrouiller ce ticket
        lastTicketDetected = ticketNo;

        final String fWoNum    = row.woNum;

        // ✅ Un WO connu directement (deep link) a priorité — ne pas l'écraser avec
        // le résultat d'une recherche par ticket_number qui pointerait vers un WO
        // différent (probablement encore le ticket de la livraison PRÉCÉDENTE, le
        // registre n'ayant pas encore émis de nouveau ticket pour la nouvelle
        // livraison). Si le ticket confirme le MÊME WO, on peut lever la priorité
        // en toute sécurité — les deux sources sont maintenant d'accord.
        if (woNumFromDirectSource) {
            if (!fWoNum.equals(currentWoNum)) {
                LogBus.api(node, "[WO-DETECT] ticket=" + ticketNo + " → WO=" + fWoNum
                    + " ignoré, WO direct prioritaire=" + currentWoNum);
                return;
            }
            woNumFromDirectSource = false; // les deux sources concordent désormais
        }

        final String fWoIdGuid = row.woIdGuid != null ? row.woIdGuid : "";
        final String fStopIdRow = row.stopid != null ? row.stopid : "";
        final String fProductIdRow = row.productid != null ? row.productid : "";
        // ✅ delivery_uid n'est pas stocké tel quel dans LcrDeliveryStatusDb —
        // il se reconstruit toujours de la même façon que dans DeliveryController
        // (numero_livraison + "-" + ticketNo). Permet de valider Field Service
        // Mobile vs l'APK pour ce même WO si une synchronisation a été manquée.
        final String fDeliveryUid = fWoNum + "-" + ticketNo;

        // ✅ Le preset doit venir en priorité de la ligne trouvée dans
        // filgo_delivery_status (row.presetL/row.produitNo — la vraie valeur de
        // CETTE livraison complétée). ActiveDeliveryStore ne sert que pour une
        // livraison EN COURS (deep link pas encore complété) — il est vidé
        // (clear()) une fois la livraison terminée.
        String fPresetStr  = (row.presetL > 0) ? String.valueOf(row.presetL) : null;
        String fProduitStr = (row.produitNo > 0) ? String.valueOf(row.produitNo) : null;
        if (fPresetStr == null || fProduitStr == null) {
            try {
                com.pa.lcr.lcp.storage.ActiveDeliveryStore ads =
                    new com.pa.lcr.lcp.storage.ActiveDeliveryStore(requireContext());
                com.pa.lcr.lcp.storage.ActiveDeliveryStore.ActiveDelivery active = ads.load();
                if (active != null && fWoNum.equals(active.woNum)) {
                    if (fPresetStr == null)  fPresetStr  = String.valueOf(active.preset);
                    if (fProduitStr == null) fProduitStr = String.valueOf(active.produit);
                }
            } catch (Exception ignored) {}
        }
        final String ffPresetStr  = fPresetStr;
        final String ffProduitStr = fProduitStr;

        ui.post(() -> {
            currentWoNum    = fWoNum;
            // ✅ CORRIGÉ (28 août 2026, demande Paul — "on utilise toujours
            // le guid du wo de fieldservice") — trouvé : seule affectation
            // à currentWoIdGuid, sur 5 dans ce fichier, sans protection
            // contre l'écrasement par une valeur vide. Une fois une
            // livraison locale (re)insérée dans LcrDeliveryStatusDb (via
            // onDeliveryEnded() ou une restauration backup) sans vrai GUID,
            // cette méthode "trouvait" cette ligne et écrasait
            // currentWoIdGuid avec "" — même si le VRAI GUID venait d'être
            // capturé par un deep link réel quelques instants plus tôt.
            // Ne descend plus jamais un GUID valide vers une valeur vide.
            if (fWoIdGuid != null && !fWoIdGuid.isEmpty()) currentWoIdGuid = fWoIdGuid;
            poserGuidsFs(fWoNum, fStopIdRow, fProductIdRow);
            LogBus.api(node, "[WO-DETECT] WO trouvé=" + fWoNum + " deliveryUid=" + fDeliveryUid);
            if (txtTicketNo != null)
                txtTicketNo.setText("Ticket Number : " + ticketNo);
            if (txtDeliveryUid != null)
                txtDeliveryUid.setText("Delivery UID : " + fDeliveryUid);
            // ✅ CORRIGÉ (28 août 2026, demande Paul — "je ne reste pas sur
            // le résultat du scan... il doit rester comme le produit, pas
            // besoin de quoi que ce soit dans le registre pour le preset")
            // — rechercherWoDepuisRegistre() est rappelée PLUSIEURS fois
            // pendant une session (init, +3.5s après CONNECTED sans WO,
            // réactivation du tab) et écrasait produit/preset avec un
            // numéro brut à CHAQUE appel, sans jamais vérifier si déjà
            // résolu — ni un changement manuel ni un deep link, exactement
            // le genre de rafraîchissement non désiré. Ne touche plus
            // produit/preset une fois déjà résolu pour cette session.
            if (!produitDejaResoluPourCetteSession) {
                if (ffPresetStr != null && edtPreset != null)
                    edtPreset.setText(ffPresetStr);
                if (ffProduitStr != null && spnProduct != null) {
                    String labelWo = ffProduitStr;
                    try {
                        int idxWo = Integer.parseInt(ffProduitStr);
                        if (idxWo >= 1 && idxWo <= 16 && serialFromArgs != null) {
                            com.pa.lcr.lcp.storage.RegisterProductStore storeWo =
                                    new com.pa.lcr.lcp.storage.RegisterProductStore(requireContext());
                            try {
                                com.pa.lcr.lcp.storage.RegisterProductStore.Row rowWo =
                                        storeWo.findByNoteIdx(serialFromArgs, idxWo - 1);
                                if (rowWo != null) labelWo = rowWo.toSpinnerLabel();
                            } finally {
                                try { storeWo.close(); } catch (Exception ignored) {}
                            }
                        }
                    } catch (NumberFormatException ignored) {}
                    spnProduct.setText(labelWo, false);
                }
            }
            rafraichirCumulWo();
            // ✅ AJOUTÉ (28 août 2026, demande Paul — "tu n'as pas tenu
            // compte de la restauration du ticket si la BD est vide pour
            // le retour-wo") — trouvé : cette méthode (lookupWoForTicket)
            // a déjà toute la cascade de restauration (BD locale →
            // Dataverse → backup JSON, avec réinsertion dans
            // LcrDeliveryStatusDb au besoin) — mais tourne sur un thread
            // SÉPARÉ (remoteSearchExecutor), totalement indépendant de
            // updateButtons(). L'appel RETOUR_WO de l'init (avec son
            // CountDownLatch de 3s) ne pouvait pas attendre cette cascade
            // — un appel réseau Dataverse peut prendre bien plus
            // longtemps. Résultat : btnRetourWO se décidait AVANT que la
            // restauration n'ait fini, trouvait la BD vide, et rien ne le
            // redéclenchait une fois la restauration terminée avec succès
            // quelques secondes plus tard. Redéclenché ici, explicitement,
            // dès que cette restauration réussit — la seule vraie
            // confirmation que la donnée est enfin disponible pour la
            // décision du bouton.
            updateButtons(controller != null ? controller.getState() : null);
        });
    }

    // ✅ Dialog liste de toutes les livraisons du WO
    private void afficherDetailLivraisonsWo() {
        if (currentWoNum == null || currentWoNum.isEmpty()) return;
        safeBg(() -> {
            try {
                com.pa.lcr.lcp.storage.LcrDeliveryStatusDb db =
                    new com.pa.lcr.lcp.storage.LcrDeliveryStatusDb(requireContext());
                java.util.List<com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow> rows;
                try {
                    rows = db.getAllForWo(currentWoNum);
                } finally {
                    try { db.close(); } catch (Exception ignored) {}
                }

                StringBuilder sb = new StringBuilder();
                sb.append("WO : ").append(currentWoNum).append("\n");
                sb.append("─────────────────────────\n");
                double totalNet = 0, totalGross = 0;
                for (com.pa.lcr.lcp.storage.LcrDeliveryStatusDb.DeliveryRow r : rows) {
                    if (r.netL > 0) {
                        String uid = currentWoNum + "-" + r.ticketNo;
                        sb.append("Ticket : ").append(r.ticketNo)
                          .append("  (UID: ").append(uid).append(")\n");
                        sb.append(String.format(java.util.Locale.ROOT,
                            "  NET: %.3f L  GROSS: %.3f L\n", r.netL, r.grossL));
                        totalNet   += r.netL;
                        totalGross += r.grossL;
                    }
                }
                sb.append("─────────────────────────\n");
                sb.append(String.format(java.util.Locale.ROOT,
                    "TOTAL NET  : %.3f L\n", totalNet));
                sb.append(String.format(java.util.Locale.ROOT,
                    "TOTAL GROSS: %.3f L\n", totalGross));
                sb.append(rows.size() + " livraison(s)");

                final String msg = sb.toString();
                ui.post(() -> {
                    if (!isAdded() || getView() == null) return;
                    new android.app.AlertDialog.Builder(requireContext())
                        .setTitle("Livraisons — WO " + currentWoNum)
                        .setMessage(msg)
                        .setPositiveButton("Retour", null)
                        .show();
                });
            } catch (Exception e) {
                LogBus.api(node, "[WO-DETAIL] ERR: " + safeMsg(e));
            }
        });
    }


}
