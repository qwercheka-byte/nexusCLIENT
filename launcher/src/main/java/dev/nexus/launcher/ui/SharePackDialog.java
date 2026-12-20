package dev.nexus.launcher.ui;

import dev.nexus.launcher.core.FileUtil;
import dev.nexus.launcher.curseforge.NexusShare;
import dev.nexus.launcher.game.GameProcess;
import dev.nexus.launcher.i18n.I18n;
import dev.nexus.launcher.instance.Instance;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;

import java.io.File;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** UI for choosing precisely what goes into a self-contained share archive. */
final class SharePackDialog {
    private record Source(Path path, NexusShare.Metadata metadata, List<NexusShare.Choice> choices) {}
    private SharePackDialog() {}

    static void chooseInstalled(MainWindow window) {
        DirectoryChooser picker = new DirectoryChooser();
        picker.setTitle(I18n.t("share.chooseFolder"));
        File dir = picker.showDialog(window.stage());
        if (dir == null) return;
        Path path = dir.toPath();
        Fx.async(() -> new Source(path, NexusShare.metadata(path), NexusShare.choices(path)),
                source -> show(window, source, null),
                e -> Modal.message(I18n.t("share.error"), I18n.t("share.folderError", Fx.errorText(e))));
    }
    static void exportInstance(MainWindow window, Instance inst) {
        if (running(inst)) { Modal.message(I18n.t("share.error"), I18n.t("share.stopFirst")); return; }
        Fx.async(() -> new Source(inst.gameDir(), NexusShare.metadata(inst), NexusShare.choices(inst.gameDir())),
                source -> show(window, source, inst),
                e -> Modal.message(I18n.t("share.error"), Fx.errorText(e)));
    }
    private static boolean running(Instance inst) {
        return inst != null && (GameProcess.running(inst) != null || LaunchController.isPreparing(inst));
    }
    private static void show(MainWindow window, Source source, Instance inst) {
        Modal m = Modal.of(I18n.t("share.title")).width(660);
        NexusShare.Metadata md = source.metadata();
        Label meta = Fx.label(I18n.t("share.metadata", md.name(), md.mc(), md.loader().display(),
                md.loaderVersion() == null ? "" : md.loaderVersion()), "dim");
        meta.setWrapText(true);
        Label info = Fx.label(I18n.t("share.explain"), "settings-note"); info.setWrapText(true);
        VBox items = new VBox(5);
        for (NexusShare.Choice choice : source.choices()) {
            CheckBox box = new CheckBox(choice.name()); box.setSelected(choice.defaultSelected());
            box.setUserData(choice.name()); items.getChildren().add(box);
        }
        ScrollPane scroll = new ScrollPane(items); scroll.setFitToWidth(true); scroll.setPrefViewportHeight(180);
        Label privacy = Fx.label(I18n.t("share.privacy"), "settings-note"); privacy.setWrapText(true);
        CheckBox confirm = new CheckBox(I18n.t("share.confirm")); confirm.setWrapText(true);
        m.content(meta, info, scroll, privacy, confirm);
        Button cancel = m.closeButton(I18n.t("common.cancel"), null, null);
        Button export = m.button(I18n.t("share.save"), "primary", () -> {});
        export.setOnAction(e -> {
            if (running(inst)) { Toasts.error(I18n.t("share.stopFirst")); return; }
            if (!confirm.isSelected()) { Toasts.error(I18n.t("share.confirmRequired")); return; }
            Set<String> selected = new LinkedHashSet<>();
            items.getChildren().forEach(n -> { CheckBox box = (CheckBox)n; if (box.isSelected()) selected.add((String)box.getUserData()); });
            if (selected.isEmpty()) { Toasts.error(I18n.t("share.selectRequired")); return; }
            FileChooser picker = new FileChooser(); picker.setTitle(I18n.t("share.save"));
            picker.getExtensionFilters().add(new FileChooser.ExtensionFilter("Nexus ZIP", "*.zip"));
            picker.setInitialFileName(FileUtil.safeName(md.name()) + "-nexus.zip");
            File output = picker.showSaveDialog(window.stage());
            if (output == null) return;
            export.setDisable(true); cancel.setDisable(true); scroll.setDisable(true); confirm.setDisable(true);
            m.closable(false); export.setText(I18n.t("share.saving"));
            Fx.async(() -> { NexusShare.export(source.path(), md, selected, output.toPath()); return null; }, result -> {
                m.close(); Modal.message(I18n.t("share.success"), I18n.t("share.saved", output.getAbsolutePath()));
            }, error -> {
                m.closable(true); export.setDisable(false); cancel.setDisable(false); scroll.setDisable(false); confirm.setDisable(false);
                export.setText(I18n.t("share.save"));
                Modal.message(I18n.t("share.error"), I18n.t("share.failed", Fx.errorText(error)));
            });
        });
        m.show();
    }
}
