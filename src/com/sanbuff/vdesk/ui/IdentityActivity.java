package com.sanbuff.vdesk.ui;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.cloud.AuthStore;
import com.sanbuff.vdesk.cloud.ProfileClient;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Base64;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.Spinner;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/** 身份资料：头像、昵称（唯一）、联系方式、个人说明。 */
public class IdentityActivity extends Activity {
    private static final int REQ_AVATAR = 51;
    private static final String[] CONTACT_LABELS = {
            "微信", "QQ", "WhatsApp", "Telegram"};
    private static final String[] CONTACT_VALUES = {
            "wechat", "qq", "whatsapp", "telegram"};

    private ImageView mAvatar;
    private EditText mNick, mContact, mBio;
    private Spinner mType;
    private TextView mStatus, mCount;
    private Button mSave;
    private String mAvatarData = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_identity);

        mAvatar = findViewById(R.id.idAvatar);
        mNick = findViewById(R.id.idNickname);
        mType = findViewById(R.id.idContactType);
        mContact = findViewById(R.id.idContactValue);
        mBio = findViewById(R.id.idBio);
        mCount = findViewById(R.id.idBioCount);
        mStatus = findViewById(R.id.idStatus);
        mSave = findViewById(R.id.idSave);

        ArrayAdapter<String> ad = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, CONTACT_LABELS);
        ad.setDropDownViewResource(
                android.R.layout.simple_spinner_dropdown_item);
        mType.setAdapter(ad);

        mAvatar.setOnClickListener(v -> pickAvatar());
        mSave.setOnClickListener(v -> save());
        mBio.addTextChangedListener(new BioWatcher(mCount));
        load();
    }

    /** d8 对匿名 TextWatcher 不稳，用静态嵌套类。 */
    private static final class BioWatcher implements TextWatcher {
        private final TextView mCount;

        BioWatcher(TextView count) { mCount = count; }

        public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
        public void onTextChanged(CharSequence s, int a, int b, int c) {}
        public void afterTextChanged(Editable s) {
            mCount.setText(s.length() + "/200");
        }
    }

    private void load() {
        mStatus.setText("正在加载…");
        new Thread(() -> {
            final ProfileClient.Result r = ProfileClient.load(this);
            runOnUiThread(() -> {
                if (!r.ok) {
                    mStatus.setText(r.error);
                    return;
                }
                JSONObject o = r.data;
                mNick.setText(o.optString("nickname", ""));
                mBio.setText(o.optString("bio", ""));
                mContact.setText(o.optString("contact_value", ""));
                String ct = o.optString("contact_type", "");
                for (int i = 0; i < CONTACT_VALUES.length; i++) {
                    if (CONTACT_VALUES[i].equals(ct)) mType.setSelection(i);
                }
                mAvatarData = o.optString("avatar", "");
                setAvatar(mAvatarData);
                String pcCode = AuthStore.pairCode(this);
                mStatus.setText("账号：" + o.optString("uid", "")
                        + (pcCode.isEmpty() ? "" : " · PC 口令：" + pcCode));
            });
        }, "identity-load").start();
    }

    private void pickAvatar() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("image/*");
            startActivityForResult(i, REQ_AVATAR);
        } catch (Throwable t) {
            try {
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.setType("image/*");
                startActivityForResult(i, REQ_AVATAR);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode,
                                    Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_AVATAR || resultCode != RESULT_OK
                || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        new Thread(() -> {
            String encoded = encodeAvatar(uri);
            runOnUiThread(() -> {
                if (encoded == null) {
                    mStatus.setText("头像读取失败");
                    return;
                }
                mAvatarData = encoded;
                setAvatar(encoded);
            });
        }, "avatar").start();
    }

    private String encodeAvatar(Uri uri) {
        try {
            InputStream in = getContentResolver().openInputStream(uri);
            if (in == null) return null;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(in, null, o);
            in.close();
            int sample = 1;
            while (o.outWidth / sample > 512 || o.outHeight / sample > 512) {
                sample *= 2;
            }
            in = getContentResolver().openInputStream(uri);
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeStream(in, null, o2);
            in.close();
            if (bmp == null) return null;
            int w = bmp.getWidth(), h = bmp.getHeight();
            int side = Math.min(w, h);
            Bitmap crop = Bitmap.createBitmap(bmp, (w - side) / 2,
                    (h - side) / 2, side, side);
            Bitmap scaled = Bitmap.createScaledBitmap(crop, 256, 256, true);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, bo);
            String b64 = Base64.encodeToString(bo.toByteArray(),
                    Base64.NO_WRAP);
            return "data:image/jpeg;base64," + b64;
        } catch (Throwable t) {
            return null;
        }
    }

    private void setAvatar(String data) {
        int pad = Math.round(26 * getResources().getDisplayMetrics().density);
        if (data == null || !data.startsWith("data:image/")) {
            mAvatar.setPadding(pad, pad, pad, pad);
            mAvatar.setScaleType(ImageView.ScaleType.FIT_CENTER);
            mAvatar.setImageResource(android.R.drawable.ic_menu_myplaces);
            return;
        }
        try {
            int comma = data.indexOf(',');
            byte[] b = Base64.decode(data.substring(comma + 1),
                    Base64.DEFAULT);
            Bitmap bmp = BitmapFactory.decodeByteArray(b, 0, b.length);
            mAvatar.setPadding(0, 0, 0, 0);
            mAvatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
            mAvatar.setImageBitmap(bmp);
        } catch (Throwable t) {
            mAvatar.setPadding(pad, pad, pad, pad);
            mAvatar.setScaleType(ImageView.ScaleType.FIT_CENTER);
            mAvatar.setImageResource(android.R.drawable.ic_menu_myplaces);
        }
    }

    private void save() {
        String nick = mNick.getText().toString().trim();
        String contact = mContact.getText().toString().trim();
        String bio = mBio.getText().toString().trim();
        if (nick.isEmpty() || nick.length() > 24) {
            mStatus.setText("昵称需为 1-24 个字符");
            return;
        }
        if (contact.length() > 64) {
            mStatus.setText("联系方式过长");
            return;
        }
        if (bio.length() > 200) {
            mStatus.setText("个人说明最多 200 字");
            return;
        }
        int idx = mType.getSelectedItemPosition();
        String type = idx >= 0 && idx < CONTACT_VALUES.length
                ? CONTACT_VALUES[idx] : "";
        if (contact.isEmpty()) type = "";
        final String ctype = type;
        mSave.setEnabled(false);
        mStatus.setText("正在保存…");
        new Thread(() -> {
            final ProfileClient.Result r = ProfileClient.save(this, nick,
                    ctype, contact, bio, mAvatarData);
            runOnUiThread(() -> {
                mSave.setEnabled(true);
                mStatus.setText(r.ok ? "已保存" : r.error);
                if (r.ok) finish();
            });
        }, "identity-save").start();
    }
}
