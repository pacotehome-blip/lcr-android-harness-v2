package com.pa.lcr.lcp.storage;

import android.content.Context;

import com.pa.lcrdemo.config.LcrConfig;

/**
 * NomBd — nom du fichier SQLite selon l'environnement Dataverse courant (10 dec 2026, demande Paul :
 * "un fichier par environnement"). DEV garde les noms historiques (aucune migration, aucune donnee
 * deplacee) ; QA / STAGING / PROD ont leur propre fichier : lcr_delivery.db -> lcr_delivery_qa.db, etc.
 *
 * L'environnement vient de LcrConfig (fichier de config, mis a jour par le deeplink via "orgurl").
 * Les helpers SQLite sont crees a chaque usage : le changement d'environnement est donc pris en compte
 * a la creation suivante, sans redemarrage.
 *
 * Chemin : app/src/main/java/com/pa/lcr/lcp/storage/NomBd.java
 */
public final class NomBd {

    private NomBd() {}

    /** Etiquette lisible de l'environnement courant, toujours renseignee : "dev", "qa", "staging", "prod". */
    public static String etiquette(Context ctx) {
        String env = null;
        try { env = LcrConfig.getEnvironmentName(ctx); } catch (Exception ignored) {}
        if (env == null) return "dev";
        String e = env.trim().toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "");
        return e.isEmpty() ? "dev" : e;
    }

    /** Nom de fichier pour la base "base" (ex. "lcr_delivery.db") dans l'environnement courant. */
    public static String pour(Context ctx, String base) {
        String env;
        try {
            env = LcrConfig.getEnvironmentName(ctx);
        } catch (Exception e) {
            return base;
        }
        if (env == null) return base;
        String suffixe = env.trim().toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (suffixe.isEmpty() || "dev".equals(suffixe)) return base;
        if (base.endsWith(".db")) return base.substring(0, base.length() - 3) + "_" + suffixe + ".db";
        return base + "_" + suffixe;
    }
}
