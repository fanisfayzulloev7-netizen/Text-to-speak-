package uz.ovoz.tts;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.util.Base64;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final String API = "https://generativelanguage.googleapis.com/v1beta/";
    private static final String MODEL = "gemini-3.8-flash-tts";
    private static final int PER_GENDER = 50;
    private static final int SAVE_REQUEST = 1;

    private static final String[] LANGS = {"Русский", "English", "O‘zbekcha"};
    private static final String[] CODES = {"ru", "en", "uz"};
    private static final String[] SAMPLES = {
            "Привет! Это мой голос. Как дела?",
            "Hello! This is my voice. How are you?",
            "Salom! Bu mening ovozim. Qalaysiz?"};
    private static final String[] GENDERS = {"female", "male"};

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final List<String> voiceIds = new ArrayList<>();
    private ArrayAdapter<String> voiceAdapter;
    private EditText keyField, textField;
    private Spinner langSpinner, genderSpinner, voiceSpinner;
    private Button loadButton, speakButton, saveButton;
    private TextView status;
    private MediaPlayer player;
    private byte[] lastAudio;
    private SharedPreferences prefs;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("ovoz", MODE_PRIVATE);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, pad);

        keyField = new EditText(this);
        keyField.setHint("Gemini API ключ");
        keyField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        keyField.setText(prefs.getString("key", ""));
        box.addView(keyField);

        langSpinner = spinner(box, "Язык", LANGS);
        genderSpinner = spinner(box, "Голос для", new String[]{"Девочки (женские)", "Мальчики (мужские)"});

        loadButton = button(box, "Загрузить голоса");
        voiceAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new ArrayList<>());
        voiceSpinner = new Spinner(this);
        voiceSpinner.setAdapter(voiceAdapter);
        box.addView(voiceSpinner);

        textField = new EditText(this);
        textField.setMinLines(5);
        textField.setText(SAMPLES[0]);
        box.addView(textField);

        speakButton = button(box, "▶ Озвучить");
        Button stopButton = button(box, "■ Стоп");
        saveButton = button(box, "Сохранить WAV");
        saveButton.setEnabled(false);
        status = new TextView(this);
        box.addView(status);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);
        setContentView(scroll);

        langSpinner.setOnItemSelectedListener(onSelect(() -> {
            String current = textField.getText().toString();
            for (String sample : SAMPLES) {
                if (current.equals(sample) || current.isEmpty()) {
                    textField.setText(SAMPLES[langSpinner.getSelectedItemPosition()]);
                    break;
                }
            }
        }));
        genderSpinner.setOnItemSelectedListener(onSelect(() -> {
            voiceIds.clear();
            voiceAdapter.clear();
        }));
        loadButton.setOnClickListener(v -> loadVoices());
        speakButton.setOnClickListener(v -> speak());
        stopButton.setOnClickListener(v -> stopPlayer());
        saveButton.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("audio/wav");
            intent.putExtra(Intent.EXTRA_TITLE, "ovoz.wav");
            startActivityForResult(intent, SAVE_REQUEST);
        });
    }

    private Spinner spinner(LinearLayout box, String label, String[] items) {
        TextView title = new TextView(this);
        title.setText(label);
        box.addView(title);
        Spinner s = new Spinner(this);
        s.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, items));
        box.addView(s);
        return s;
    }

    private Button button(LinearLayout box, String label) {
        Button b = new Button(this);
        b.setText(label);
        box.addView(b);
        return b;
    }

    private AdapterView.OnItemSelectedListener onSelect(Runnable action) {
        return new AdapterView.OnItemSelectedListener() {
            private int last = 0;

            @Override
            public void onItemSelected(AdapterView<?> p, View v, int position, long id) {
                if (position != last) {
                    last = position;
                    action.run();
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> p) {
            }
        };
    }

    private String apiKey() {
        String key = keyField.getText().toString().trim();
        prefs.edit().putString("key", key).apply();
        if (key.isEmpty()) status.setText("Сначала вставьте API ключ");
        return key;
    }

    private void busy(boolean on, String message) {
        loadButton.setEnabled(!on);
        speakButton.setEnabled(!on);
        genderSpinner.setEnabled(!on);
        status.setText(message);
    }

    private void loadVoices() {
        String key = apiKey();
        if (key.isEmpty()) return;
        String gender = GENDERS[genderSpinner.getSelectedItemPosition()];
        String lang = CODES[langSpinner.getSelectedItemPosition()];
        busy(true, "Загружаю голоса…");
        worker.execute(() -> {
            try {
                // Сначала голоса выбранного языка, затем остальные из трёх языков и все прочие
                List<String> ids = new ArrayList<>();
                List<String> names = new ArrayList<>();
                List<JSONObject> all = new ArrayList<>();
                String token = "";
                for (int page = 0; page < 10; page++) {
                    String url = API + "voices?type=prebuilt&page_size=1000&gender=" + gender
                            + (token.isEmpty() ? "" : "&page_token=" + Uri.encode(token));
                    JSONObject json = new JSONObject(request(url, key, null));
                    JSONArray voices = json.optJSONArray("voices");
                    if (voices != null) {
                        for (int i = 0; i < voices.length(); i++) all.add(voices.getJSONObject(i));
                    }
                    token = json.optString("next_page_token", "");
                    if (token.isEmpty()) break;
                }
                String[] order = {lang, "ru", "en", "uz", ""};
                for (String prefix : order) {
                    for (JSONObject voice : all) {
                        String id = voice.getString("id");
                        String code = voice.optString("language_code", "");
                        if (ids.size() < PER_GENDER && code.startsWith(prefix) && !ids.contains(id)) {
                            ids.add(id);
                            names.add((ids.size()) + ". " + voice.optString("display_name", id)
                                    + (code.isEmpty() ? "" : " (" + code + ")"));
                        }
                    }
                }
                runOnUiThread(() -> {
                    voiceIds.clear();
                    voiceIds.addAll(ids);
                    voiceAdapter.clear();
                    voiceAdapter.addAll(names);
                    busy(false, "Голосов: " + ids.size());
                });
            } catch (Exception e) {
                runOnUiThread(() -> busy(false, "Ошибка: " + e.getMessage()));
            }
        });
    }

    private void speak() {
        String key = apiKey();
        if (key.isEmpty()) return;
        String text = textField.getText().toString().trim();
        int selected = voiceSpinner.getSelectedItemPosition();
        if (text.isEmpty() || selected < 0 || selected >= voiceIds.size()) {
            status.setText("Загрузите голоса и напишите текст");
            return;
        }
        String voice = voiceIds.get(selected);
        stopPlayer();
        busy(true, "Озвучиваю…");
        worker.execute(() -> {
            try {
                JSONObject content = new JSONObject().put("type", "text").put("text", text);
                JSONObject input = new JSONObject().put("type", "user_input")
                        .put("content", new JSONArray().put(content));
                JSONObject body = new JSONObject()
                        .put("model", MODEL)
                        .put("input", new JSONArray().put(input))
                        .put("response_format", new JSONObject().put("type", "audio"))
                        .put("generation_config", new JSONObject().put("speech_config",
                                new JSONArray().put(new JSONObject().put("voice", voice))));
                byte[] audio = extractAudio(new JSONObject(
                        request(API + "interactions", key, body.toString())));
                File file = new File(getCacheDir(), "speech.wav");
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(audio);
                }
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    lastAudio = audio;
                    saveButton.setEnabled(true);
                    busy(false, "Готово");
                    play(file);
                });
            } catch (Exception e) {
                runOnUiThread(() -> busy(false, "Ошибка: " + e.getMessage()));
            }
        });
    }

    private static byte[] extractAudio(JSONObject response) throws Exception {
        String data = null;
        JSONArray steps = response.getJSONArray("steps");
        for (int i = 0; i < steps.length(); i++) {
            JSONArray content = steps.getJSONObject(i).optJSONArray("content");
            if (content == null) continue;
            for (int j = 0; j < content.length(); j++) {
                JSONObject item = content.getJSONObject(j);
                if ("audio".equals(item.optString("type"))) data = item.getString("data");
            }
        }
        if (data == null) throw new Exception("в ответе нет аудио");
        return Base64.decode(data, Base64.DEFAULT);
    }

    private static String request(String url, String key, String body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(20000);
            c.setReadTimeout(120000);
            c.setRequestProperty("x-goog-api-key", key);
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                try (OutputStream out = c.getOutputStream()) {
                    out.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            int code = c.getResponseCode();
            InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            if (in != null) {
                try (InputStream stream = in) {
                    byte[] chunk = new byte[8192];
                    int n;
                    while ((n = stream.read(chunk)) > 0) buffer.write(chunk, 0, n);
                }
            }
            String result = buffer.toString("UTF-8");
            if (code >= 400) {
                String short_ = result.length() > 300 ? result.substring(0, 300) : result;
                throw new Exception("HTTP " + code + ": " + short_);
            }
            return result;
        } finally {
            c.disconnect();
        }
    }

    private void play(File file) {
        try {
            stopPlayer();
            player = new MediaPlayer();
            player.setDataSource(file.getAbsolutePath());
            player.prepare();
            player.start();
        } catch (Exception e) {
            status.setText("Не удалось воспроизвести: " + e.getMessage());
        }
    }

    private void stopPlayer() {
        if (player != null) {
            player.release();
            player = null;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != SAVE_REQUEST || resultCode != RESULT_OK || data == null
                || lastAudio == null) return;
        try (OutputStream out = getContentResolver().openOutputStream(data.getData())) {
            out.write(lastAudio);
            status.setText("Сохранено");
        } catch (Exception e) {
            status.setText("Не сохранено: " + e.getMessage());
        }
    }

    @Override
    protected void onDestroy() {
        stopPlayer();
        worker.shutdownNow();
        super.onDestroy();
    }
}
