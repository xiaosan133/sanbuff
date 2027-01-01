package com.sanbuff.vdesk.ui;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.agent.LlmConfig;
import com.sanbuff.vdesk.cloud.AuthStore;
import com.sanbuff.vdesk.cloud.CloudAgentClient;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

/** 模型配置：选择预设模型（或自定义）、填写接口地址与 API Key，保存到 files/llm_config.json。 */
public class ModelConfigActivity extends Activity {

    private static final class Preset {
        final String label, base, model;
        Preset(String label, String base, String model) {
            this.label = label; this.base = base; this.model = model;
        }
    }

    private static final Preset[] PRESETS = {
            new Preset("DeepSeek · deepseek-chat", "https://api.deepseek.com/v1", "deepseek-chat"),
            new Preset("DeepSeek · deepseek-reasoner", "https://api.deepseek.com/v1", "deepseek-reasoner"),
            new Preset("OpenAI · gpt-4o-mini", "https://api.openai.com/v1", "gpt-4o-mini"),
            new Preset("Moonshot · moonshot-v1-8k", "https://api.moonshot.cn/v1", "moonshot-v1-8k"),
            new Preset("通义千问 · qwen-plus",
                    "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus"),
            new Preset("自定义", "", ""),
    };
    private static final int CUSTOM = PRESETS.length - 1;

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private Spinner mSpinner;
    private EditText mEtBase, mEtModel, mEtKey;
    private Button mBtnSave, mBtnValidate;
    private Switch mSwCloud;
    private TextView mCloudHint;
    private TextView mStatus;
    private boolean mLoading;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_model_config);

        mSpinner = findViewById(R.id.spinnerModel);
        mEtBase = findViewById(R.id.etBaseUrl);
        mEtModel = findViewById(R.id.etModel);
        mEtKey = findViewById(R.id.etApiKey);
        mBtnSave = findViewById(R.id.btnSave);
        mBtnValidate = findViewById(R.id.btnValidate);
        mStatus = findViewById(R.id.tvStatus);
        mSwCloud = findViewById(R.id.swCloudAgent);
        mCloudHint = findViewById(R.id.tvCloudAgentHint);
        boolean logged = !AuthStore.uid(this).isEmpty();
        boolean eligible = logged;
        mSwCloud.setVisibility(View.VISIBLE);
        mCloudHint.setVisibility(View.VISIBLE);
        mSwCloud.setEnabled(eligible);
        mSwCloud.setAlpha(eligible ? 1f : 0.45f);
        mCloudHint.setAlpha(eligible ? 1f : 0.45f);
        mCloudHint.setText(eligible
                ? "登录账号即可使用云端模型，无需配置本地 API Key"
                : "请先登录账号后开启云端 Agent");
        if (eligible) {
            mSwCloud.setChecked(LlmConfig.cloudAgent(this));
            mSwCloud.setOnCheckedChangeListener((btn, on) -> {
                LlmConfig.setCloudAgent(this, on);
                if (!on) {
                    mStatus.setText("已切回本地执行");
                    return;
                }
                mStatus.setText("正在开启云端 Agent…");
                new Thread(() -> {
                    final CloudAgentClient.Res r = CloudAgentClient.enable(this);
                    mMain.post(() -> {
                        if (r.ok) {
                            mStatus.setText("云端 Agent 已开启（设备已连接云端）");
                            Toast.makeText(this, "云端 Agent 已开启", Toast.LENGTH_SHORT).show();
                        } else {
                            mStatus.setText("云端 Agent 开启失败：" + r.error);
                        }
                    });
                }, "cloudagent-enable").start();
            });
        } else {
            mSwCloud.setChecked(false);
        }

        String[] labels = new String[PRESETS.length];
        for (int i = 0; i < PRESETS.length; i++) labels[i] = PRESETS[i].label;
        ArrayAdapter<String> ad = new ArrayAdapter<String>(this,
                R.layout.item_model_option, labels);
        ad.setDropDownViewResource(R.layout.item_model_option);
        mSpinner.setAdapter(ad);
        mSpinner.setOnItemSelectedListener(new PresetListener(this));

        mBtnSave.setOnClickListener(v -> save());
        mBtnValidate.setOnClickListener(v -> validate());

        load();
    }

    private void applyPreset(int pos) {
        if (mLoading || pos < 0 || pos >= CUSTOM) return;
        Preset pr = PRESETS[pos];
        mEtBase.setText(pr.base);
        mEtModel.setText(pr.model);
    }

    /** 静态嵌套类：d8 对匿名泛型回调会内部崩溃，沿用工程里"静态嵌套"的写法。 */
    private static final class PresetListener implements AdapterView.OnItemSelectedListener {
        private final ModelConfigActivity mA;
        PresetListener(ModelConfigActivity a) { mA = a; }
        @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
            mA.applyPreset(pos);
        }
        @Override public void onNothingSelected(AdapterView<?> p) { }
    }

    private void load() {
        JSONObject cfg = LlmConfig.read(this);
        String base = LlmConfig.base(cfg);
        String model = LlmConfig.model(cfg);
        String key = LlmConfig.key(cfg);
        mLoading = true;
        int sel = CUSTOM;
        for (int i = 0; i < CUSTOM; i++) {
            if (PRESETS[i].base.equals(base) && PRESETS[i].model.equals(model)) {
                sel = i;
                break;
            }
        }
        if (base.isEmpty() && model.isEmpty() && key.isEmpty()) {
            sel = 0;
            base = PRESETS[0].base;
            model = PRESETS[0].model;
        }
        mSpinner.setSelection(sel);
        mEtBase.setText(base);
        mEtModel.setText(model);
        mEtKey.setText(key);
        mLoading = false;
    }

    private boolean save() {
        String base = mEtBase.getText().toString().trim();
        String model = mEtModel.getText().toString().trim();
        String key = mEtKey.getText().toString().trim();
        boolean cloud = LlmConfig.cloudAgent(this);
        if (base.isEmpty() || model.isEmpty() || key.isEmpty()) {
            if (cloud) {
                mStatus.setText("云端 Agent 已启用（无需本地 API Key）");
                return true;
            }
            mStatus.setText("接口地址、模型名称、API Key 都不能为空");
            return false;
        }
        String r = LlmConfig.save(this, base, key, model);
        if ("ok".equals(r)) {
            mStatus.setText(cloud ? "已保存（云端 Agent 已启用）" : "已保存");
            Toast.makeText(this, "模型配置已保存", Toast.LENGTH_SHORT).show();
            return true;
        }
        mStatus.setText(r);
        return false;
    }

    private void validate() {
        String base = mEtBase.getText().toString().trim();
        String model = mEtModel.getText().toString().trim();
        String key = mEtKey.getText().toString().trim();
        if (LlmConfig.cloudAgent(this) && (base.isEmpty() || model.isEmpty() || key.isEmpty())) {
            mBtnValidate.setEnabled(false);
            mStatus.setText("正在连接云端 Agent…");
            new Thread(() -> {
                final CloudAgentClient.Res r = CloudAgentClient.ensureChannel(this);
                mMain.post(() -> {
                    mBtnValidate.setEnabled(true);
                    mStatus.setText(r.ok ? "云端 Agent 连接正常" : "云端 Agent 不可用：" + r.error);
                });
            }, "cloudagent-check").start();
            return;
        }
        if (base.isEmpty() || model.isEmpty() || key.isEmpty()) {
            mStatus.setText("请先填写接口地址、模型名称和 API Key");
            return;
        }
        mBtnSave.setEnabled(false);
        mBtnValidate.setEnabled(false);
        mStatus.setText("正在验证 Key…");
        new Thread(() -> {
            final String r = LlmConfig.validate(base, key, model);
            mMain.post(() -> {
                mBtnSave.setEnabled(true);
                mBtnValidate.setEnabled(true);
                if ("ok".equals(r)) {
                    mStatus.setText("Key 验证通过");
                    save();
                } else {
                    mStatus.setText("Key 不可用：" + r);
                }
            });
        }, "llm-validate").start();
    }
}
