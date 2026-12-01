package local.ccguitweaks;

import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.openapi.updateSettings.impl.PluginUpdateSourceService;
import com.intellij.openapi.updateSettings.impl.UpdateSettings;

import java.util.List;

/**
 * Источник обновлений на GitHub.
 *
 * 1. Один раз прописывает адрес updatePlugins.xml в список репозиториев плагинов IDE
 *    (Settings → Plugins → ⚙ → Manage Plugin Repositories). Флаг в PropertiesComponent: если пользователь
 *    потом удалит адрес вручную, мы его не возвращаем.
 * 2. С 2026.x у каждого плагина свой источник обновлений, и IDE ищет обновления только в нём. У плагина,
 *    поставленного с диска, источника нет — обновлений он не получит ни откуда. Поэтому, если источник
 *    не задан, ставим наш репозиторий. Выбор пользователя (если источник уже задан) не трогаем.
 */
final class UpdateSource {
  static final String URL = "https://github.com/Uximy/cc-gui-tweaks/releases/latest/download/updatePlugins.xml";
  private static final String ADDED = "ccGuiTweaks.repoAdded";

  private UpdateSource() {}

  static void ensure() {
    ApplicationManager.getApplication().invokeLater(() -> {
      try {
        if (!PropertiesComponent.getInstance().getBoolean(ADDED)) {
          List<String> hosts = UpdateSettings.getInstance().getStoredPluginHosts();
          if (!hosts.contains(URL)) {
            hosts.add(URL);
            Tweaks.LOG.info(Tweaks.P + "добавлен источник обновлений " + URL);
          }
          PropertiesComponent.getInstance().setValue(ADDED, true);
        }
      } catch (Throwable t) {
        Tweaks.LOG.info(Tweaks.P + "источник обновлений не добавлен: " + t);
      }
      try {
        PerPlugin.ensure();
      } catch (LinkageError e) {
        // IDE до 2026.x: источника на плагин нет, обновления ищутся во всех репозиториях.
      } catch (Throwable t) {
        Tweaks.LOG.info(Tweaks.P + "источник обновлений плагина не задан: " + t);
      }
    });
  }

  /** Отдельный класс: грузится только при вызове, поэтому на старых IDE без PluginUpdateSourceService не мешает. */
  private static final class PerPlugin {
    static void ensure() {
      PluginUpdateSourceService svc = PluginUpdateSourceService.getInstance();
      PluginId id = PluginId.getId(Tweaks.ID);
      if (svc.getPersistedPluginUpdateSourceId(id) != null) return;
      svc.setPluginUpdateSourceId(id, svc.createCustomRepositoryPluginUpdateSourceId(URL));
      Tweaks.LOG.info(Tweaks.P + "источник обновлений плагина: " + URL);
    }
  }
}
