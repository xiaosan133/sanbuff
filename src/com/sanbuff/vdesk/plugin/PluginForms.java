package com.sanbuff.vdesk.plugin;

import com.sanbuff.vdesk.R;

import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;

/** 插件表单渲染器（placement = device_edit / app_settings）。 */
public final class PluginForms {
    private static final int T_TEXT = 0;
    private static final int T_NUMBER = 1;
    private static final int T_SWITCH = 2;
    private static final int T_COORD = 3;
    private static final int T_SELECT = 4;

    private PluginForms() {}

    public static final class Binder {
        String key;
        String key2;      /* coordinate 自定义 lng key */
        String latKey;    /* coordinate 自定义 lat key */
        int type;
        View v1;
        View v2;
    }

    public static final class FormState {
        public String plugin;
        public String placement;
        public String scope;
        final ArrayList<Binder> binders = new ArrayList<Binder>();

        public JSONObject collect() {
            JSONObject o = new JSONObject();
            try {
                for (Binder b : binders) {
                    if (b.type == T_SWITCH) {
                        o.put(b.key, ((Switch) b.v1).isChecked());
                    } else if (b.type == T_SELECT) {
                        Object sel = ((Spinner) b.v1).getSelectedItem();
                        o.put(b.key, sel == null ? "" : String.valueOf(sel));
                    } else if (b.type == T_COORD) {
                        String lat = ((EditText) b.v1).getText().toString().trim();
                        String lng = ((EditText) b.v2).getText().toString().trim();
                        String lk = b.latKey != null && !b.latKey.isEmpty()
                                ? b.latKey : b.key + ".lat";
                        String gk = b.key2 != null && !b.key2.isEmpty()
                                ? b.key2 : b.key + ".lng";
                        if (!lat.isEmpty()) o.put(lk, numOrStr(lat));
                        if (!lng.isEmpty()) o.put(gk, numOrStr(lng));
                    } else {
                        String v = ((EditText) b.v1).getText().toString().trim();
                        o.put(b.key, b.type == T_NUMBER ? numOrStr(v) : v);
                    }
                }
            } catch (Throwable ignored) {
            }
            return o;
        }
    }

    private static Object numOrStr(String s) {
        try {
            if (!s.isEmpty()) return Double.parseDouble(s);
        } catch (Throwable ignored) {
        }
        return s;
    }

    private static TextView title(Activity a, String text, float size, boolean bold) {
        TextView tv = new TextView(a);
        tv.setText(text);
        tv.setTextSize(size);
        if (bold) tv.setTypeface(null, android.graphics.Typeface.BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = 18;
        tv.setLayoutParams(lp);
        return tv;
    }

    private static EditText edit(Activity a, String hint, String value, boolean number) {
        EditText et = new EditText(a);
        et.setHint(hint);
        et.setSingleLine(true);
        et.setInputType(number
                ? android.text.InputType.TYPE_CLASS_NUMBER
                    | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                    | android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
                : android.text.InputType.TYPE_CLASS_TEXT);
        et.setText(value == null ? "" : value);
        et.setTextSize(13f);
        et.setBackgroundResource(R.drawable.bg_input_field);
        int pad = (int) (10 * a.getResources().getDisplayMetrics().density);
        et.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = 8;
        et.setLayoutParams(lp);
        return et;
    }

    private static String valStr(JSONObject values, String key, String def) {
        if (values == null) return def;
        Object o = values.opt(key);
        return o == null || o == JSONObject.NULL ? def : String.valueOf(o);
    }

    /** 渲染 placement 对应插件表单，并返回可用于保存的 FormState 列表。 */
    public static ArrayList<FormState> render(Activity a, LinearLayout container,
                                              String placement, String ctxJson, String scope) {
        return render(a, container, placement, ctxJson, scope, null);
    }

    /** onlyPlugin 非空时只渲染该插件的表单（不显示启用开关）。 */
    public static ArrayList<FormState> render(Activity a, LinearLayout container,
                                              String placement, String ctxJson, String scope,
                                              String onlyPlugin) {
        ArrayList<FormState> out = new ArrayList<FormState>();
        boolean single = onlyPlugin != null && !onlyPlugin.isEmpty();
        if (container == null) return out;
        container.removeAllViews();
        String raw = null;
        try {
            raw = com.sanbuff.sdk.plugin.runtime.LuaPluginHost.nativeUiSchema(placement, ctxJson);
        } catch (Throwable t) {
            android.util.Log.w("PluginForms", "ui schema: " + t);
            return out;
        }
        if (raw == null || raw.trim().isEmpty()) return out;
        JSONObject root;
        try {
            root = new JSONObject(raw);
        } catch (Throwable t) {
            android.util.Log.w("PluginForms", "bad ui schema json");
            return out;
        }
        JSONArray forms = root.optJSONArray("forms");
        if (forms == null) return out;
        for (int fi = 0; fi < forms.length(); fi++) {
            JSONObject f = forms.optJSONObject(fi);
            if (f == null) continue;
            String plugin = f.optString("plugin", "");
            JSONObject schema = f.optJSONObject("schema");
            JSONObject values = f.optJSONObject("values");
            if (plugin.isEmpty() || schema == null) continue;
            if (single && !onlyPlugin.equals(plugin)) continue;

            FormState st = new FormState();
            st.plugin = plugin;
            st.placement = placement;
            st.scope = scope;
            /* 插件名 + 启用开关同一行（开关紧跟标题，不带“启用插件”文字） */
            LinearLayout head = new LinearLayout(a);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(android.view.Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams headlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            headlp.topMargin = 18;
            head.setLayoutParams(headlp);
            TextView htv = title(a, schema.optString("title", plugin), 16f, true);
            LinearLayout.LayoutParams htvp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            htvp.topMargin = 0;
            htv.setLayoutParams(htvp);
            head.addView(htv);
            if (!single) {
                Switch en = new Switch(a);
                en.setChecked(f.optBoolean("enabled", false));
                en.setContentDescription("启用插件");
                head.addView(en, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                Binder eb = new Binder();
                eb.key = "_enabled";
                eb.type = T_SWITCH;
                eb.v1 = en;
                st.binders.add(eb);
            }
            container.addView(head);

            JSONArray sections = schema.optJSONArray("sections");
            if (sections != null) for (int si = 0; si < sections.length(); si++) {
                JSONObject sec = sections.optJSONObject(si);
                if (sec == null) continue;
                String stitle = sec.optString("title", "");
                if (!stitle.isEmpty()) container.addView(title(a, stitle, 14f, true));
                JSONArray fields = sec.optJSONArray("fields");
                if (fields == null) continue;
                for (int ji = 0; ji < fields.length(); ji++) {
                    JSONObject field = fields.optJSONObject(ji);
                    if (field == null) continue;
                    String key = field.optString("key", "");
                    String type = field.optString("type", "text");
                    String label = field.optString("label", key);
                    String ph = field.optString("placeholder", label);
                    if (key.isEmpty()) continue;
                    Binder b = new Binder();
                    b.key = key;
                    if ("switch".equals(type)) {
                        Switch sw = new Switch(a);
                        sw.setText(label);
                        sw.setChecked(values != null ? values.optBoolean(key, field.optBoolean("default", false))
                                : field.optBoolean("default", false));
                        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        lp.topMargin = 12;
                        sw.setLayoutParams(lp);
                        container.addView(sw);
                        b.type = T_SWITCH;
                        b.v1 = sw;
                    } else if ("select".equals(type)) {
                        container.addView(title(a, label, 13f, false));
                        Spinner sp = new Spinner(a);
                        JSONArray opts = field.optJSONArray("options");
                        ArrayList<String> list = new ArrayList<String>();
                        if (opts != null) for (int k = 0; k < opts.length(); k++) list.add(opts.optString(k));
                        ArrayAdapter<String> ad = new ArrayAdapter<String>(a,
                                android.R.layout.simple_spinner_item, list);
                        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
                        sp.setAdapter(ad);
                        String cur = valStr(values, key, field.optString("default", ""));
                        int pos = list.indexOf(cur);
                        if (pos >= 0) sp.setSelection(pos);
                        container.addView(sp);
                        b.type = T_SELECT;
                        b.v1 = sp;
                    } else if ("row".equals(type)) {
                        /* 通用横向字段行：fields 内子字段按 weight 分配宽度（如 IP:端口 = 8:2） */
                        JSONArray rfs = field.optJSONArray("fields");
                        if (rfs == null || rfs.length() == 0) continue;
                        String rlabel = field.optString("label", "");
                        if (!rlabel.isEmpty()) container.addView(title(a, rlabel, 13f, false));
                        LinearLayout row = new LinearLayout(a);
                        row.setOrientation(LinearLayout.HORIZONTAL);
                        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        rlp.topMargin = 8;
                        row.setLayoutParams(rlp);
                        for (int ri = 0; ri < rfs.length(); ri++) {
                            JSONObject sf = rfs.optJSONObject(ri);
                            if (sf == null) continue;
                            String skey = sf.optString("key", "");
                            if (skey.isEmpty()) continue;
                            String stype = sf.optString("type", "text");
                            String slabel = sf.optString("label", skey);
                            String sph = sf.optString("placeholder", slabel);
                            float w = (float) sf.optDouble("weight", 1.0);
                            if (w <= 0) w = 1f;
                            LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                                    0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
                            flp.rightMargin = 14;
                            Binder sb = new Binder();
                            sb.key = skey;
                            if ("switch".equals(stype)) {
                                Switch sw = new Switch(a);
                                sw.setText(slabel);
                                sw.setChecked(values != null ? values.optBoolean(skey, sf.optBoolean("default", false))
                                        : sf.optBoolean("default", false));
                                sw.setLayoutParams(flp);
                                row.addView(sw);
                                sb.type = T_SWITCH;
                                sb.v1 = sw;
                            } else if ("select".equals(stype)) {
                                Spinner sp = new Spinner(a);
                                JSONArray opts = sf.optJSONArray("options");
                                ArrayList<String> list = new ArrayList<String>();
                                if (opts != null) for (int k = 0; k < opts.length(); k++) list.add(opts.optString(k));
                                ArrayAdapter<String> ad = new ArrayAdapter<String>(a,
                                        android.R.layout.simple_spinner_item, list);
                                ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
                                sp.setAdapter(ad);
                                String cur = valStr(values, skey, sf.optString("default", ""));
                                int pos = list.indexOf(cur);
                                if (pos >= 0) sp.setSelection(pos);
                                sp.setLayoutParams(flp);
                                row.addView(sp);
                                sb.type = T_SELECT;
                                sb.v1 = sp;
                            } else {
                                boolean snum = "number".equals(stype);
                                EditText et = edit(a, sph, valStr(values, skey, sf.optString("default", "")), snum);
                                et.setLayoutParams(flp);
                                row.addView(et);
                                sb.type = snum ? T_NUMBER : T_TEXT;
                                sb.v1 = et;
                            }
                            st.binders.add(sb);
                        }
                        container.addView(row);
                        continue;
                    } else if ("coordinate".equals(type)) {
                        /* 坐标：并排两个等宽输入框（可选 weights=[8,2] 调比例；lat_key/lng_key 自定义键名） */
                        String clabel = field.optString("label", "");
                        if (!clabel.isEmpty()) container.addView(title(a, clabel, 13f, false));
                        String latKey = field.optString("lat_key", "");
                        String lngKey = field.optString("lng_key", "");
                        String useLat = !latKey.isEmpty() ? latKey : key + ".lat";
                        String useLng = !lngKey.isEmpty() ? lngKey : key + ".lng";
                        String phLat = field.optString("placeholder", "纬度");
                        String phLng = field.optString("placeholder_lng", "经度");
                        float wLat = 1f, wLng = 1f;
                        JSONArray ws = field.optJSONArray("weights");
                        if (ws != null && ws.length() >= 2) {
                            wLat = (float) ws.optDouble(0, 1.0);
                            wLng = (float) ws.optDouble(1, 1.0);
                            if (wLat <= 0) wLat = 1f;
                            if (wLng <= 0) wLng = 1f;
                        }
                        LinearLayout row = new LinearLayout(a);
                        row.setOrientation(LinearLayout.HORIZONTAL);
                        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        rlp.topMargin = 8;
                        row.setLayoutParams(rlp);
                        EditText lat = edit(a, phLat,
                                valStr(values, useLat, field.optString("lat", "")), true);
                        EditText lng = edit(a, phLng,
                                valStr(values, useLng, field.optString("lng", "")), true);
                        LinearLayout.LayoutParams lpLat = new LinearLayout.LayoutParams(
                                0, ViewGroup.LayoutParams.WRAP_CONTENT, wLat);
                        lpLat.rightMargin = 14;
                        lat.setLayoutParams(lpLat);
                        lng.setLayoutParams(new LinearLayout.LayoutParams(
                                0, ViewGroup.LayoutParams.WRAP_CONTENT, wLng));
                        row.addView(lat);
                        row.addView(lng);
                        container.addView(row);
                        b.type = T_COORD;
                        b.v1 = lat;
                        b.v2 = lng;
                        b.latKey = latKey;
                        b.key2 = lngKey;
                    } else {
                        boolean num = "number".equals(type);
                        EditText et = edit(a, ph, valStr(values, key, field.optString("default", "")), num);
                        container.addView(et);
                        b.type = num ? T_NUMBER : T_TEXT;
                        b.v1 = et;
                    }
                    st.binders.add(b);
                }
            }
            out.add(st);
        }
        return out;
    }
}
