package com.pa.lcr.lcp.transport;

import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.content.Context;

import java.util.Locale;

/**
 * ✅ AJOUTÉ (16 déc. 2026, demande Paul — « des pages d'impression garbage sortent des imprimantes quand l'APK
 * cherche le registre »). Un seul endroit qui décide si un appareil Bluetooth appairé est une IMPRIMANTE : on ne lui
 * envoie jamais d'octets LCP (une imprimante les imprime tels quels).
 *
 * La logique vient de MainActivity.estImprimanteBt (30 oct. 2026), déplacée ici pour que la recherche automatique
 * (MultiRegisterApiFacadeImpl.api_btActivate : démarrage, reconnexion, scan de candidats) l'utilise aussi — elle
 * parcourait tous les appareils appairés sans ce test. Reconnue par : sa MAC dans les imprimantes ajoutées dans
 * Filgo-Registre (imprimante_citerne), sa classe Bluetooth « Imaging », ou un nom de modèle (PJ-, RJ-, QL-, TD-, TM-).
 * Au moindre doute d'accès (permission, erreur), l'appareil n'est PAS exclu : le comportement d'avant est conservé.
 */
public final class BtFiltre {
    private BtFiltre() {}

    public static boolean estImprimante(Context ctx, BluetoothDevice d) {
        if (d == null) return false;
        String raison = null;
        try {
            String mac = d.getAddress() == null ? "" : d.getAddress().trim().toUpperCase(Locale.ROOT);
            try {
                for (com.pa.lcr.lcp.storage.ImprimanteCiterneStore.Row r
                        : new com.pa.lcr.lcp.storage.ImprimanteCiterneStore(ctx).listAll()) {
                    if (r.btMac != null && mac.equals(r.btMac.trim().toUpperCase(Locale.ROOT))) {
                        raison = "imprimante ajoutée dans Filgo-Registre";
                        break;
                    }
                }
            } catch (Exception ignored) {}
            if (raison == null) {
                try {
                    BluetoothClass bc = d.getBluetoothClass();
                    if (bc != null && bc.getMajorDeviceClass() == BluetoothClass.Device.Major.IMAGING) {
                        raison = "classe Bluetooth imprimante";
                    }
                } catch (SecurityException ignored) {}
            }
            if (raison == null) {
                String nom = null;
                try { nom = d.getName(); } catch (SecurityException ignored) {}
                if (nom != null) {
                    String n = nom.trim().toUpperCase(Locale.ROOT);
                    if (n.startsWith("PJ-") || n.startsWith("RJ-") || n.startsWith("QL-")
                            || n.startsWith("TD-") || n.startsWith("TM-")) {
                        raison = "nom de modèle d'imprimante (" + nom + ")";
                    }
                }
            }
            if (raison != null) {
                try { com.pa.lcr.lcp.log.LogBus.ui(0, "[MEDIA] BT " + mac + " = imprimante (" + raison + ") : aucune commande envoyée"); }
                catch (Exception ignored) {}
                return true;
            }
        } catch (Exception ignored) {}
        return false;
    }
}
