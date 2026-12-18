package com.pa.lcrdemo;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import com.pa.lcr.lcp.storage.DeeplinkHistoriqueStore;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * FILGO-REGISTRE -- ecran "Historique des deeplinks" : les deeplinks recus pendant les 30 derniers jours
 * (environnement courant). Un clic ouvre le detail (URI complete, copiable). Aucun deeplink n'est rejoue d'ici :
 * rejouer un lcrdemo://livraison demarrerait une livraison.
 */
public class DeeplinkHistoriqueActivity extends Activity {

    private final SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CANADA_FRENCH);
    private TextView titre;
    private final List<DeeplinkHistoriqueStore.Row> lignes = new ArrayList<>();
    private ArrayAdapter<DeeplinkHistoriqueStore.Row> adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 24, 24, 24);

        titre = new TextView(this);
        titre.setTextSize(20);
        titre.setTypeface(Typeface.DEFAULT_BOLD);
        titre.setPadding(0, 0, 0, 16);
        root.addView(titre);

        ListView liste = new ListView(this);
        adapter = new ArrayAdapter<DeeplinkHistoriqueStore.Row>(this, android.R.layout.simple_list_item_2,
                android.R.id.text1, lignes) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View v = super.getView(position, convertView, parent);
                DeeplinkHistoriqueStore.Row r = lignes.get(position);
                ((TextView) v.findViewById(android.R.id.text1)).setText(
                        fmt.format(new Date(r.recuMs)) + "  ·  " + r.host + "  ·  " + r.env.toUpperCase(Locale.ROOT));
                String l = r.woNum.isEmpty() ? "(sans WO)" : r.woNum;
                if (!r.serialId.isEmpty()) l += "  ·  série " + r.serialId;
                ((TextView) v.findViewById(android.R.id.text2)).setText(l);
                return v;
            }
        };
        liste.setAdapter(adapter);
        liste.setOnItemClickListener((p, v, pos, id) -> detail(lignes.get(pos)));
        root.addView(liste, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        lignes.clear();
        lignes.addAll(DeeplinkHistoriqueStore.liste(this));
        adapter.notifyDataSetChanged();
        titre.setText("Historique des deeplinks — " + lignes.size() + " (" + DeeplinkHistoriqueStore.JOURS_MAX
                + " derniers jours)");
    }

    private void detail(final DeeplinkHistoriqueStore.Row r) {
        StringBuilder sb = new StringBuilder();
        sb.append("Reçu le : ").append(fmt.format(new Date(r.recuMs))).append('\n');
        sb.append("Type : ").append(r.host).append('\n');
        sb.append("WO : ").append(r.woNum).append('\n');
        sb.append("Série : ").append(r.serialId).append('\n');
        sb.append("BT MAC : ").append(r.btMac).append('\n');
        sb.append("Environnement : ").append(r.env.toUpperCase(Locale.ROOT)).append('\n');
        sb.append("orgurl : ").append(r.orgUrl).append("\n\n");
        sb.append(r.uri);
        TextView tv = new TextView(this);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(11);
        tv.setPadding(24, 16, 24, 16);
        tv.setTextIsSelectable(true);
        tv.setText(sb.toString());
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("Deeplink")
                .setView(sv)
                .setPositiveButton("Copier l'URI", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("deeplink", r.uri));
                    Toast.makeText(this, "URI copiée", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Fermer", null)
                .show();
    }
}
