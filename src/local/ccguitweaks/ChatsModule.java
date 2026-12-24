package local.ccguitweaks;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.ui.jcef.JBCefBrowserBase;
import com.intellij.util.concurrency.AppExecutorUtil;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Срок хранения чатов. CC GUI своей истории не ведёт — он читает переписки Claude Code
 * из ~/.claude/projects/&lt;проект&gt;/*.jsonl, а Claude Code при запуске сессии удаляет те, что старше
 * cleanupPeriodDays (по умолчанию 30 дней). Модуль ставит этот ключ в ~/.claude/settings.json
 * (или $CLAUDE_CONFIG_DIR/settings.json) и не трогает в файле ничего другого.
 *
 * Прежнее значение запоминается при первом включении; при выключении возвращается,
 * если ключ с тех пор не меняли руками. Содержимое файла в лог не пишется.
 */
final class ChatsModule {
  private static final String KEY = "cleanupPeriodDays";
  private static final String ORIG = "ccGuiTweaks.chats.orig"; // прежнее значение ключа или "none", если его не было
  private static final String SET = "ccGuiTweaks.chats.set";   // значение, которое поставили мы
  private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

  private static volatile String error = "";

  private ChatsModule() {}

  static Path base() {
    String dir = System.getenv("CLAUDE_CONFIG_DIR");
    return dir != null && !dir.isBlank() ? Path.of(dir) : Path.of(System.getProperty("user.home"), ".claude");
  }

  static Path file() {
    return base().resolve("settings.json");
  }

  /** Приводит settings.json в соответствие с настройками и сообщает состояние странице. */
  static void apply() {
    AppExecutorUtil.getAppExecutorService().execute(() -> {
      sync();
      if (Tweaks.running()) Tweaks.broadcast(call());
    });
  }

  static void onReady(JBCefBrowserBase b) {
    AppExecutorUtil.getAppExecutorService().execute(() -> Tweaks.exec(b, call()));
  }

  private static String call() {
    return "window.__cct&&__cct.chats&&__cct.chats(" + state() + ")";
  }

  private static synchronized void sync() {
    if (!Tweaks.running()) return;
    PropertiesComponent pc = PropertiesComponent.getInstance();
    boolean want = Settings.bool("chats", "enabled");
    int days = Math.max(1, Math.min(36500, Settings.integer("chats", "days")));
    try {
      JsonObject root = read();
      Integer cur = value(root);
      String orig = pc.getValue(ORIG);
      if (want) {
        if (orig == null) pc.setValue(ORIG, cur == null ? "none" : Integer.toString(cur));
        if (cur == null || cur != days) {
          root.addProperty(KEY, days);
          write(root);
          Tweaks.LOG.info(Tweaks.P + "чаты: " + KEY + " " + (cur == null ? "не задан" : cur) + " → " + days);
        }
        pc.setValue(SET, Integer.toString(days));
      } else if (orig != null) {
        String set = pc.getValue(SET);
        if (cur != null && set != null && Integer.toString(cur).equals(set)) {
          if (orig.equals("none")) root.remove(KEY);
          else root.addProperty(KEY, Integer.parseInt(orig));
          write(root);
          Tweaks.LOG.info(Tweaks.P + "чаты: " + KEY + " возвращён к " + (orig.equals("none") ? "умолчанию" : orig));
        }
        pc.unsetValue(ORIG);
        pc.unsetValue(SET);
      }
      error = "";
    } catch (Exception e) {
      error = e instanceof BadJson ? "settings.json не разбирается как JSON — файл не трогаю" : "не удалось записать settings.json: " + e.getClass().getSimpleName();
      Tweaks.LOG.info(Tweaks.P + "чаты: " + error);
    }
  }

  private static final class BadJson extends IOException {
    BadJson() { super("bad json"); }
  }

  private static JsonObject read() throws IOException {
    Path f = file();
    if (!Files.exists(f)) return new JsonObject();
    String text = Files.readString(f, StandardCharsets.UTF_8);
    if (text.isBlank()) return new JsonObject();
    try {
      JsonElement e = JsonParser.parseString(text);
      if (!e.isJsonObject()) throw new BadJson();
      return e.getAsJsonObject();
    } catch (BadJson e) {
      throw e;
    } catch (Exception e) {
      throw new BadJson();
    }
  }

  private static Integer value(JsonObject root) {
    JsonElement v = root.get(KEY);
    if (v == null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isNumber()) return null;
    try {
      return v.getAsInt();
    } catch (Exception e) {
      return null;
    }
  }

  /** Атомарная запись рядом с файлом; если settings.json — ссылка, пишем в её цель. */
  private static void write(JsonObject root) throws IOException {
    Path f = file();
    if (Files.exists(f)) f = f.toRealPath();
    Path dir = f.getParent();
    Files.createDirectories(dir);
    Path tmp = Files.createTempFile(dir, "settings.json.", ".cct");
    try {
      Files.writeString(tmp, GSON.toJson(root) + "\n", StandardCharsets.UTF_8);
      try {
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
      }
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  /** Текущее значение ключа, наше ли оно, и сколько переписок сейчас лежит на диске. */
  private static String state() {
    JsonObject s = new JsonObject();
    s.addProperty("path", file().toString());
    if (!error.isEmpty()) s.addProperty("error", error);
    try {
      Integer cur = value(read());
      if (cur != null) s.addProperty("value", cur);
      String set = PropertiesComponent.getInstance().getValue(SET);
      s.addProperty("ours", cur != null && set != null && Integer.toString(cur).equals(set));
    } catch (Exception e) {
      if (error.isEmpty()) s.addProperty("error", "settings.json не читается");
    }
    int count = 0;
    long oldest = 0;
    Path projects = base().resolve("projects");
    if (Files.isDirectory(projects)) {
      try (DirectoryStream<Path> ps = Files.newDirectoryStream(projects, Files::isDirectory)) {
        for (Path p : ps) {
          try (DirectoryStream<Path> fs = Files.newDirectoryStream(p, "*.jsonl")) {
            for (Path f : fs) {
              long t = Files.getLastModifiedTime(f).toMillis();
              count++;
              if (oldest == 0 || t < oldest) oldest = t;
            }
          } catch (IOException ignored) {
          }
        }
      } catch (IOException ignored) {
      }
    }
    s.addProperty("count", count);
    if (oldest > 0) s.addProperty("oldest", oldest);
    return s.toString();
  }
}
