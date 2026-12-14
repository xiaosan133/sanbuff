package com.vdesk;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.RadioButton;
import android.widget.TextView;

import com.sanbuff.ai.agent.AgentRuntime;
import com.sanbuff.ai.platform.AgentGateway;

/** 登录 / 注册：登录要用户名 + 密码；注册再加 6 位邀请码。
 *  成功后 token 写回 files/agent_source.json，并重装 agent 云端（prompt / 技能权限）。 */
public class LoginActivity extends Activity {
    private final Handler mMain = new Handler(Looper.getMainLooper());

    private RadioButton mRbLogin, mRbRegister;
    private EditText mEtUser, mEtPass, mEtPass2, mEtInvite;
    private View mPass2Box, mInviteBox;
    private TextView mTvStatus;
    private Button mBtnSubmit;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_login);

        mRbLogin = findViewById(R.id.rbLogin);
        mRbRegister = findViewById(R.id.rbRegister);
        mEtUser = findViewById(R.id.etUser);
        mEtPass = findViewById(R.id.etPass);
        mEtPass2 = findViewById(R.id.etPass2);
        mEtInvite = findViewById(R.id.etInvite);
        mPass2Box = findViewById(R.id.pass2Box);
        mInviteBox = findViewById(R.id.inviteBox);
        mTvStatus = findViewById(R.id.tvStatus);
        mBtnSubmit = findViewById(R.id.btnSubmit);

        String uid = AuthStore.uid(this);
        if (!uid.isEmpty()) {
            mEtUser.setText(uid);
            mTvStatus.setText("当前账户：" + uid
                    + (AuthStore.role(this).isEmpty() ? "" : "（" + AuthStore.role(this) + "）"));
        }

        mRbLogin.setOnCheckedChangeListener((v, checked) -> updateMode());
        mRbRegister.setOnCheckedChangeListener((v, checked) -> updateMode());
        mBtnSubmit.setOnClickListener(v -> submit());
        updateMode();
    }

    private boolean registerMode() {
        return mRbRegister.isChecked();
    }

    private void updateMode() {
        boolean reg = registerMode();
        mPass2Box.setVisibility(reg ? View.VISIBLE : View.GONE);
        mInviteBox.setVisibility(reg ? View.VISIBLE : View.GONE);
        mBtnSubmit.setText(reg ? "注册" : "登录");
    }

    private void submit() {
        final String uid = mEtUser.getText().toString().trim();
        final String pw = mEtPass.getText().toString();
        final String invite = mEtInvite.getText().toString().trim();
        final boolean reg = registerMode();

        if (!uid.matches("[A-Za-z0-9_.-]{3,32}")) {
            mTvStatus.setText("用户名需为 3-32 位字母/数字/_ . -");
            return;
        }
        if (pw.length() < 6 || pw.length() > 64) {
            mTvStatus.setText("密码长度需为 6-64 位");
            return;
        }
        if (reg && !pw.equals(mEtPass2.getText().toString())) {
            mTvStatus.setText("两次输入的密码不一致");
            return;
        }
        if (reg && !invite.matches("[A-Za-z0-9]{6}")) {
            mTvStatus.setText("邀请码为 6 位字母/数字（区分大小写）");
            return;
        }

        mBtnSubmit.setEnabled(false);
        mTvStatus.setText(reg ? "正在注册…" : "正在登录…");
        new Thread(() -> {
            final AuthClient.Result r = reg
                    ? AuthClient.register(LoginActivity.this, uid, pw, invite)
                    : AuthClient.login(LoginActivity.this, uid, pw);
            mMain.post(() -> onResult(r));
        }, "login").start();
    }

    private void onResult(AuthClient.Result r) {
        mBtnSubmit.setEnabled(true);
        if (!r.ok()) {
            mTvStatus.setText(r.error);
            return;
        }
        AuthStore.save(this, r.uid, r.token, r.role);
        if (!r.pairCode.isEmpty()) AuthStore.savePairCode(this, r.pairCode);
        boolean written = AuthStore.writeSourceToken(this, r.token);
        AgentGateway.refreshCloud(getApplicationContext());
        AgentRuntime.setUser(r.uid);
        mTvStatus.setText(written
                ? "已登录：" + r.uid + (r.role.isEmpty() ? "" : "（" + r.role + "）")
                : "已登录，但 token 未能写回 agent_source.json");
        finish();
    }
}
