package local.ccguitweaks;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.ui.jcef.JBCefBrowserBase;
import com.intellij.util.concurrency.AppExecutorUtil;

import com.google.gson.JsonArray;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Чаты Claude Code: срок хранения и перенос между проектами.
 *
 * Срок хранения. CC GUI своей истории не ведёт — он читает переписки Claude Code
 * из ~/.claude/projects/&lt;проект&gt;/*.jsonl, а Claude Code при запуске сессии удаляет те, что старше
 * cleanupPeriodDays (по умолчанию 30 дней). Модуль ставит этот ключ в ~/.claude/settings.json
 * (или $CLAUDE_CONFIG_DIR/settings.json) и не трогает в файле ничего другого.
 *
 * Прежнее значение запоминается при первом включении; при выключении возвращается,
 * если ключ с тех пор не меняли руками. Содержимое файла в лог не пишется.
 *
 * Перенос. Чат — это ~/.claude/projects/&lt;проект&gt;/&lt;id&gt;.jsonl (плюс одноимённая папка с вложениями), а проект —
 * это рабочая папка, в которой каждый не-буквенно-цифровой символ пути заменён на «-». Перенос кладёт файл в папку
 * другого проекта и меняет в записях рабочую папку (cwd) на новую — больше ничего в чате не трогается.
 */
final class ChatsModule {
  private static final String KEY = "cleanupPeriodDays";
  private static final String ORIG = "ccGuiTweaks.chats.orig"; // прежнее значение ключа или "none", если его не было
  private static final String SET = "ccGuiTweaks.chats.set";   // значение, которое поставили мы
  private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

  private static volatile String error = "";
  private static final Pattern SID = Pattern.compile("[0-9a-fA-F-]{36}");
  private static final Pattern CWD = Pattern.compile("\"cwd\":\"((?:[^\"\\\\]|\\\\.)*)\"");
  private static final long BUSY_MS = 15_000;          // файл менялся только что — чат, скорее всего, идёт прямо сейчас

  private record Proj(String dir, String path) {}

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

  // ---------- перенос чата в другой проект ----------

  static String enc(String path) {
    return path.replaceAll("[^A-Za-z0-9]", "-");
  }

  /** reg: list:&lt;id чата&gt; | move:{"sid":..,"to":..}. Ответ уходит на страницу через __cct.chatsMove. */
  static void command(JBCefBrowserBase b, String cmd) {
    if (!Settings.bool("chats", "move")) return;
    AppExecutorUtil.getAppExecutorService().execute(() -> {
      JsonObject out = new JsonObject();
      try {
        if (cmd.startsWith("list:")) {
          String sid = cmd.substring(5);
          out.addProperty("sid", sid);
          out.addProperty("kind", "list");
          Path src = SID.matcher(sid).matches() ? find(sid) : null;
          if (src == null) out.addProperty("error", "Чат не найден на диске");
          else {
            JsonArray arr = new JsonArray();
            for (Proj p : projects().values()) {
              if (p.dir().equals(src.getParent().getFileName().toString())) continue;
              JsonObject o = new JsonObject();
              o.addProperty("dir", p.dir());
              o.addProperty("path", p.path());
              o.addProperty("name", Path.of(p.path()).getFileName() == null ? p.path() : Path.of(p.path()).getFileName().toString());
              arr.add(o);
            }
            out.add("projects", arr);
          }
        } else if (cmd.startsWith("move:")) {
          JsonObject in = JsonParser.parseString(cmd.substring(5)).getAsJsonObject();
          String sid = in.get("sid").getAsString(), to = in.get("to").getAsString();
          out.addProperty("sid", sid);
          out.addProperty("kind", "move");
          String err = move(sid, to);
          if (err != null) out.addProperty("error", err);
          else {
            Tweaks.LOG.info(Tweaks.P + "чаты: переписка перенесена в другой проект");
            apply();
          }
        } else return;
      } catch (Exception e) {
        out.addProperty("error", "Не удалось: " + e.getClass().getSimpleName());
        Tweaks.LOG.info(Tweaks.P + "чаты: перенос — " + e);
      }
      if (Tweaks.running()) Tweaks.exec(b, "window.__cct&&__cct.chatsMove&&__cct.chatsMove(" + out + ")");
    });
  }

  private static Path find(String sid) throws IOException {
    Path projects = base().resolve("projects");
    if (!Files.isDirectory(projects)) return null;
    try (DirectoryStream<Path> ps = Files.newDirectoryStream(projects, Files::isDirectory)) {
      for (Path p : ps) {
        Path f = p.resolve(sid + ".jsonl");
        if (Files.isRegularFile(f)) return f;
      }
    }
    return null;
  }

  /** Куда можно переносить: открытые в IDE проекты и все проекты, у которых уже есть чаты и существует папка. */
  private static Map<String, Proj> projects() {
    Map<String, Proj> all = new LinkedHashMap<>();
    for (Project pr : ProjectManager.getInstance().getOpenProjects()) {
      String bp = pr.getBasePath();
      if (bp == null) continue;
      String path = Path.of(bp).toString();
      all.putIfAbsent(enc(path), new Proj(enc(path), path));
    }
    Path projects = base().resolve("projects");
    if (Files.isDirectory(projects)) {
      try (DirectoryStream<Path> ps = Files.newDirectoryStream(projects, Files::isDirectory)) {
        for (Path dir : ps) {
          String name = dir.getFileName().toString();
          if (all.containsKey(name)) continue;
          String cwd = projectCwd(dir, name);
          if (cwd != null && Files.isDirectory(Path.of(cwd))) all.put(name, new Proj(name, cwd));
        }
      } catch (IOException ignored) {
      }
    }
    return all;
  }

  /** Рабочая папка проекта по первому cwd в его чатах; годится, только если она даёт ровно это имя папки. */
  private static String projectCwd(Path dir, String name) {
    List<Path> files = new ArrayList<>();
    try (DirectoryStream<Path> fs = Files.newDirectoryStream(dir, "*.jsonl")) {
      for (Path f : fs) files.add(f);
    } catch (IOException e) {
      return null;
    }
    files.sort(Comparator.comparingLong((Path f) -> {
      try { return -Files.getLastModifiedTime(f).toMillis(); } catch (IOException e) { return 0; }
    }));
    for (Path f : files.subList(0, Math.min(3, files.size()))) {
      String cwd = firstCwd(f);
      if (cwd != null && enc(cwd).equals(name)) return cwd;
    }
    return null;
  }

  private static String firstCwd(Path f) {
    try (BufferedReader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
      String line;
      for (int i = 0; i < 300 && (line = r.readLine()) != null; i++) {
        Matcher m = CWD.matcher(line);
        if (m.find()) return JsonParser.parseString("\"" + m.group(1) + "\"").getAsString();
      }
    } catch (Exception ignored) {
    }
    return null;
  }

  /** Возвращает текст ошибки или null, если чат перенесён. */
  private static synchronized String move(String sid, String to) throws IOException {
    if (!SID.matcher(sid).matches()) return "Некорректный id чата";
    Proj target = projects().get(to);
    if (target == null) return "Проект не найден";
    Path src = find(sid);
    if (src == null) return "Чат не найден на диске";
    Path srcDir = src.getParent(), dstDir = base().resolve("projects").resolve(target.dir());
    if (srcDir.getFileName().toString().equals(target.dir())) return "Чат уже в этом проекте";
    Path dst = dstDir.resolve(sid + ".jsonl"), srcSide = srcDir.resolve(sid), dstSide = dstDir.resolve(sid);
    if (Files.exists(dst) || Files.exists(dstSide)) return "В том проекте уже есть чат с таким id";
    if (System.currentTimeMillis() - Files.getLastModifiedTime(src).toMillis() < BUSY_MS) return "Чат сейчас используется — подождите немного и повторите";

    String old = firstCwd(src);
    Pattern p = null;
    String key = "\"cwd\":\"", repl = null;
    if (old != null && !old.equals(target.path())) {
      // Только значения cwd, равные корню старого проекта или лежащие внутри него; остальной текст не трогаем.
      p = Pattern.compile(Pattern.quote(key + esc(old)) + "(?=\"|\\\\\\\\|/)");
      repl = Matcher.quoteReplacement(key + esc(target.path()));
    }
    Files.createDirectories(dstDir);
    Path tmp = Files.createTempFile(dstDir, sid + ".", ".cct");
    boolean sideMoved = false;
    try {
      // Построчно: файлы чатов бывают в сотни мегабайт.
      try (BufferedReader r = Files.newBufferedReader(src, StandardCharsets.UTF_8);
           BufferedWriter w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
        String line;
        while ((line = r.readLine()) != null) {
          w.write(p == null ? line : p.matcher(line).replaceAll(repl));
          w.write('\n');
        }
      }
      if (Files.isDirectory(srcSide)) {
        Files.move(srcSide, dstSide);
        sideMoved = true;
      }
      Files.move(tmp, dst);
      Files.delete(src);
      return null;
    } catch (IOException e) {
      if (sideMoved) {
        try { Files.move(dstSide, srcSide); } catch (IOException ignored) { }
      }
      Files.deleteIfExists(dst);
      throw e;
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  private static String esc(String s) {
    String j = GSON.toJson(s);
    return j.substring(1, j.length() - 1);
  }
}
