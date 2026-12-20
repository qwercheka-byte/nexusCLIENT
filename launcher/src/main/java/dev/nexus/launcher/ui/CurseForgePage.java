package dev.nexus.launcher.ui;

import dev.nexus.launcher.curseforge.CurseForgeImport;
import dev.nexus.launcher.i18n.I18n;
import dev.nexus.launcher.instance.Instance;
import dev.nexus.launcher.instance.InstanceManager;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.input.Dragboard;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/** Import hub for CurseForge exports. Never claims that filename-only mod copies are verified. */
final class CurseForgePage extends VBox {
    private final MainWindow window;
    private final VBox list = new VBox(10);
    private final Button choose;

    CurseForgePage(MainWindow window) {
        this.window = window;
        getStyleClass().add("page");
        Label title=Fx.label(I18n.t("cf.title"), "h1");
        Label subtitle=Fx.label(I18n.t("cf.subtitle"), "dim"); subtitle.setWrapText(true);
        choose=Fx.button(I18n.t("cf.chooseZip"), Icons.ADD, "primary");
        choose.setId("curseforge-import");
        choose.setOnAction(e -> chooseArchive());
        HBox header=new HBox(12,new VBox(4,title,subtitle),Fx.spacer(),choose);
        header.setAlignment(Pos.CENTER_LEFT); header.getStyleClass().add("page-header");

        Label step=Fx.label(I18n.t("cf.howTitle"), "h2");
        Label explanation=Fx.label(I18n.t("cf.howText"), "dim"); explanation.setWrapText(true);
        Label note=Fx.label(I18n.t("cf.limit"), "settings-note"); note.setWrapText(true);
        Button site=Fx.button(I18n.t("cf.website"), Icons.OPEN, "ghost");
        site.setOnAction(e -> window.openLink("https://www.curseforge.com/minecraft/modpacks"));
        VBox intro=new VBox(10,step,explanation,note,site);
        intro.getStyleClass().add("card"); intro.setPadding(new Insets(18));
        VBox body=new VBox(18,header,intro,Fx.label(I18n.t("cf.imported"),"h2"),list);
        body.setMaxWidth(860); body.setPadding(new Insets(0,12,20,0));
        ScrollPane scroll=new ScrollPane(body); scroll.setFitToWidth(true);
        VBox.setVgrow(scroll, Priority.ALWAYS); getChildren().add(scroll);
        setOnDragOver(e -> {
            Dragboard d=e.getDragboard();
            if (d.hasFiles() && d.getFiles().size()==1 && isZip(d.getFiles().get(0))) e.acceptTransferModes(TransferMode.COPY);
            e.consume();
        });
        setOnDragDropped(e -> {
            Dragboard d=e.getDragboard();
            boolean valid=d.hasFiles() && d.getFiles().size()==1 && isZip(d.getFiles().get(0)) && !choose.isDisabled();
            if (valid) inspect(d.getFiles().get(0).toPath());
            e.setDropCompleted(valid); e.consume();
        });
        refresh();
    }
    private static boolean isZip(File file) { return file.isFile() && file.getName().toLowerCase(Locale.ROOT).endsWith(".zip"); }
    private void chooseArchive() {
        FileChooser chooser=new FileChooser(); chooser.setTitle(I18n.t("cf.chooseZip"));
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("CurseForge ZIP", "*.zip"));
        File file=chooser.showOpenDialog(window.stage());
        if (file != null) inspect(file.toPath());
    }
    private void inspect(Path path) {
        choose.setDisable(true);
        Fx.async(() -> CurseForgeImport.inspect(path), pack -> {
            choose.setDisable(false); confirm(path,pack);
        }, error -> {
            choose.setDisable(false); Modal.message(I18n.t("cf.errorTitle"), I18n.t("cf.invalid",Fx.errorText(error)));
        });
    }
    private void confirm(Path archive, CurseForgeImport.Pack pack) {
        Modal modal=Modal.of(I18n.t("cf.previewTitle")).width(620);
        Label metadata=Fx.label(I18n.t("cf.metadata",pack.name(),pack.mc(),pack.loader().display(),pack.loaderVersion(),pack.requiredFiles(),pack.optionalFiles()),"dim");
        metadata.setWrapText(true);
        Label advice=Fx.label(I18n.t(pack.requiredFiles()>0 ? "cf.needInstalled" : "cf.noReferences"),"settings-note"); advice.setWrapText(true);
        Label selected=Fx.label(I18n.t("cf.notSelected"),"faint","small"); selected.setWrapText(true);
        Path[] folder={null};
        Button select=Fx.button(I18n.t("cf.chooseFolder"), Icons.FOLDER, "ghost");
        select.setOnAction(e -> {
            DirectoryChooser picker=new DirectoryChooser(); picker.setTitle(I18n.t("cf.folderTitle"));
            File dir=picker.showDialog(window.stage());
            if (dir != null) { folder[0]=dir.toPath(); selected.setText(dir.toString()); }
        });
        modal.content(metadata,advice,select,selected);
        Button cancel=modal.closeButton(I18n.t("common.cancel"),null,null);
        Button accept=modal.button(I18n.t("cf.import"),"primary",() -> {});
        accept.setOnAction(e -> {
            if (pack.requiredFiles()>0 && folder[0]==null) { selected.setText(I18n.t("cf.folderRequired")); return; }
            accept.setDisable(true); cancel.setDisable(true); select.setDisable(true); modal.closable(false);
            accept.setText(I18n.t("cf.importing"));
            Path chosen=folder[0];
            Fx.async(() -> CurseForgeImport.importPack(archive,pack,chosen), result -> {
                modal.close(); window.instancesChanged(); window.select(result.instance()); refresh();
                Modal.message(I18n.t("cf.doneTitle"), I18n.t("cf.done",result.instance().name,
                        result.requiredFiles(),result.copiedModFiles()));
            }, error -> {
                modal.closable(true); accept.setDisable(false); cancel.setDisable(false); select.setDisable(false);
                accept.setText(I18n.t("cf.import"));
                Toasts.error(I18n.t("cf.failed",Fx.errorText(error)));
            });
        });
        modal.show();
    }
    void refresh() {
        list.getChildren().clear();
        List<Instance> imported=InstanceManager.all().stream().filter(i -> "curseforge".equals(i.source)).toList();
        if (imported.isEmpty()) { Label empty=Fx.label(I18n.t("cf.empty"),"dim"); empty.setWrapText(true); list.getChildren().add(empty); return; }
        for (Instance inst : imported) {
            Label name=Fx.label(inst.name,"h3");
            Label details=Fx.label(inst.describe()+" · "+I18n.t("cf.files",inst.curseForgeRequiredFiles,inst.curseForgeCopiedMods),"dim","small");
            details.setWrapText(true);
            Button open=Fx.button(I18n.t("instances.open"),Icons.OPEN,"ghost");
            open.setOnAction(e -> { window.select(inst); window.showInstance(inst,"mods"); });
            VBox text=new VBox(5,name,details); HBox.setHgrow(text,Priority.ALWAYS);
            HBox row=new HBox(12,Fx.tile(inst.name,inst.color,46),text,open);
            row.setAlignment(Pos.CENTER_LEFT); row.getStyleClass().add("card"); row.setPadding(new Insets(12));
            list.getChildren().add(row);
        }
    }
}
