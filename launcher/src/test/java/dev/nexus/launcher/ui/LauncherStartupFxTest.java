package dev.nexus.launcher.ui;

import dev.nexus.launcher.auth.AccountStore;
import dev.nexus.launcher.core.LauncherDirs;
import dev.nexus.launcher.core.Settings;
import dev.nexus.launcher.i18n.I18n;
import dev.nexus.launcher.instance.InstanceManager;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.stage.Stage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Graphical smoke test for opening the home page without a Nexus license. */
public final class LauncherStartupFxTest {
    public static void main(String[] args) throws Exception {
        Path temp = Files.createTempDirectory("nexus-startup-test-");
        System.setProperty("nexus.launcher.dir", temp.toString());
        LauncherDirs.init();
        Settings.load();
        Settings.get().checkUpdates = false;
        Settings.get().photoBackground = false;
        Settings.get().liquidBackground = false;
        Settings.get().customTitleBar = false;
        I18n.setLanguage("en");
        AccountStore.load();
        InstanceManager.reload();
        // A stale/corrupt cache must not affect startup or be deleted.
        byte[] oldCache = {1, 2, 3, 4};
        Path cache = temp.resolve("license.dat");
        Files.write(cache, oldCache);

        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Platform.startup(() -> {
            Stage stage = null;
            try {
                stage = new Stage();
                MainWindow window = new MainWindow(stage, null);
                window.show();
                Node root = stage.getScene().getRoot();
                if (!stage.isShowing() || find(root, HomePage.class) == null)
                    throw new AssertionError("Launcher did not open the home page");
                if (findStyle(root, "modal-backdrop"))
                    throw new AssertionError("A license overlay blocks the launcher");
                window.showAccounts();
                if (find(root, AccountsPage.class) == null)
                    throw new AssertionError("Minecraft accounts page is not accessible");
                window.showCurseForge();
                root.applyCss();
                ((Parent) root).layout();
                if (find(root, CurseForgePage.class) == null || root.lookup("#curseforge-import") == null
                        || root.lookup("#share-pack-folder") == null)
                    throw new AssertionError("CurseForge import and share page is not accessible");
                window.showFriends();
                root.applyCss();
                ((Parent) root).layout();
                if (find(root, FriendsPage.class) == null || root.lookup("#friends-server") == null)
                    throw new AssertionError("Friends setup page is not accessible");
                // A fake loopback profile exercises the chat layout without contacting any public service.
                Files.writeString(temp.resolve("friends-identity.json"),
                        "{\"server\":\"http://127.0.0.1:1\",\"id\":\"NX-0123456789AB\",\"name\":\"Test\",\"token\":\"" + "a".repeat(43) + "\"}");
                window.showFriends();
                root.applyCss();
                ((Parent) root).layout();
                if (find(root, FriendsPage.class) == null || root.lookup("#friends-list") == null)
                    throw new AssertionError("Connected friends page is not accessible");
                window.showHome();
                if (find(root, HomePage.class) == null)
                    throw new AssertionError("Navigation back to home failed");
                if (!java.util.Arrays.equals(oldCache, Files.readAllBytes(cache)))
                    throw new AssertionError("Existing license cache was modified");
                System.out.println("Launcher opens without license; account navigation works");
            } catch (Throwable error) {
                failure.set(error);
            } finally {
                if (stage != null) stage.hide();
                done.countDown();
            }
        });
        if (!done.await(30, TimeUnit.SECONDS)) throw new AssertionError("JavaFX startup timed out");
        Platform.exit();
        if (failure.get() != null) throw new AssertionError("Launcher startup failed", failure.get());
    }

    private static Node find(Node node, Class<?> type) {
        if (type.isInstance(node)) return node;
        if (node instanceof Parent parent) for (Node child : parent.getChildrenUnmodifiable()) {
            Node result = find(child, type);
            if (result != null) return result;
        }
        return null;
    }

    private static boolean findStyle(Node node, String style) {
        if (node.isVisible() && node.getStyleClass().contains(style)) return true;
        if (node instanceof Parent parent) for (Node child : parent.getChildrenUnmodifiable())
            if (findStyle(child, style)) return true;
        return false;
    }
}
