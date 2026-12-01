package local.ccguitweaks;

import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.updateSettings.impl.UpdateSettings;

import java.util.List;

/**
 * Источник обновлений на GitHub: один раз прописывает адрес updatePlugins.xml в список репозиториев плагинов IDE
 * (Settings → Plugins → ⚙ → Manage Plugin Repositories). Дальше IDE сама проверяет и ставит новые версии.
 *
 * Флаг в PropertiesComponent: если пользователь потом удалит адрес вручную, мы его не возвращаем.
 */
final class UpdateSource {
  static final String URL = "https://github.com/Uximy/cc-gui-tweaks/releases/latest/download/updatePlugins.xml";
  private static final String ADDED = "ccGuiTweaks.repoAdded";

  private UpdateSource() {}

  static void ensure() {
    try {
      if (PropertiesComponent.getInstance().getBoolean(ADDED)) return;
      ApplicationManager.getApplication().invokeLater(() -> {
        try {
          List<String> hosts = UpdateSettings.getInstance().getStoredPluginHosts();
          if (!hosts.contains(URL)) {
            hosts.add(URL);
            Tweaks.LOG.info(Tweaks.P + "добавлен источник обновлений " + URL);
          }
          PropertiesComponent.getInstance().setValue(ADDED, true);
        } catch (Throwable t) {
          Tweaks.LOG.info(Tweaks.P + "источник обновлений не добавлен: " + t);
        }
      });
    } catch (Throwable t) {
      Tweaks.LOG.info(Tweaks.P + "источник обновлений не добавлен: " + t);
    }
  }
}
