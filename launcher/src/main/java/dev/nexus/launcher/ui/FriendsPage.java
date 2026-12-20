package dev.nexus.launcher.ui;

import dev.nexus.launcher.auth.Account;
import dev.nexus.launcher.auth.AccountStore;
import dev.nexus.launcher.friends.FriendsClient;
import dev.nexus.launcher.i18n.I18n;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.util.Duration;

import java.io.File;
import java.io.IOException;
import java.util.List;

/** Optional server-backed friends and chat. No network request occurs before the user connects. */
final class FriendsPage extends VBox implements MainWindow.Page {
    private final MainWindow window;
    private final VBox content = new VBox(12);
    private final Timeline polling = new Timeline(new KeyFrame(Duration.seconds(10), e -> refresh()));
    private FriendsClient client;
    private boolean active = true, fetching, refreshAgain, sending, uploading;
    private ListView<FriendsClient.Friend> friends;
    private VBox incoming, outgoing, messages;
    private ScrollPane messageScroll, requestsScroll;
    private Label status;
    private TextField input;
    private Button send, upload;
    private String renderedPeer = "";
    private List<FriendsClient.Message> renderedMessages = List.of();

    FriendsPage(MainWindow window) {
        this.window = window;
        getStyleClass().add("page");
        Label title = Fx.label(I18n.t("friends.title"), "h1");
        Label sub = Fx.label(I18n.t("friends.subtitle"), "dim"); sub.setWrapText(true);
        VBox head = new VBox(4,title,sub); head.getStyleClass().add("page-header");
        VBox.setVgrow(content, Priority.ALWAYS);
        getChildren().addAll(head,content);
        polling.setCycleCount(Timeline.INDEFINITE);
        try {
            client = FriendsClient.load();
            if (client == null) setup(); else connected();
        } catch (IOException e) {
            Label error = Fx.label(I18n.t("friends.identityError",Fx.errorText(e)),"settings-note"); error.setWrapText(true);
            content.getChildren().setAll(error);
        }
    }
    private void setup() {
        Label note=Fx.label(I18n.t("friends.setupNote"),"settings-note"); note.setWrapText(true);
        Label caution=Fx.label(I18n.t("friends.setupPrivacy"),"dim"); caution.setWrapText(true);
        TextField server=new TextField(); server.setId("friends-server"); server.setPromptText("https://friends.example.com"); server.setMaxWidth(540);
        TextField name=new TextField(); name.setPromptText(I18n.t("friends.nameHint")); name.setMaxWidth(300);
        Account account=AccountStore.active(); if (account!=null) name.setText(account.name);
        Button connect=Fx.button(I18n.t("friends.connect"),Icons.ADD,"primary");
        connect.setOnAction(e -> {
            String url=server.getText().trim(), display=name.getText().trim();
            if (url.isBlank() || display.isBlank()) { Toasts.error(I18n.t("friends.fill")); return; }
            connect.setDisable(true); server.setDisable(true); name.setDisable(true);
            Fx.async(() -> FriendsClient.register(url,display), result -> {
                if (!active) return;
                client=result; connected();
            }, error -> {
                if (!active) return;
                connect.setDisable(false); server.setDisable(false); name.setDisable(false);
                Modal.message(I18n.t("friends.error"), I18n.t("friends.connectError",describeError(error)));
            });
        });
        content.getChildren().setAll(note,caution,Fx.label(I18n.t("friends.server"),"h3"),server,
                Fx.label(I18n.t("friends.displayName"),"h3"),name,connect);
    }
    private void connected() {
        FriendsClient.Identity id=client.identity();
        Label who=Fx.label(I18n.t("friends.myId",id.name(),id.id()),"h3"); who.setWrapText(true);
        Button copy=Fx.button(I18n.t("friends.copyId"),Icons.COPY,"ghost");
        copy.setOnAction(e -> { ClipboardContent data=new ClipboardContent(); data.putString(id.id()); Clipboard.getSystemClipboard().setContent(data); Toasts.success(I18n.t("friends.copied")); });
        TextField add=new TextField(); add.setPromptText("NX-XXXXXXXXXXXX"); add.setPrefColumnCount(18);
        Button request=Fx.button(I18n.t("friends.add"),Icons.ADD,"primary");
        request.setOnAction(e -> {
            String peer=add.getText().trim().toUpperCase(java.util.Locale.ROOT);
            if (!FriendsClient.validId(peer)) { Toasts.error(I18n.t("friends.badId")); return; }
            request.setDisable(true);
            Fx.async(() -> { client.requestFriend(peer); return null; }, result -> {
                if (!active) return; request.setDisable(false); add.clear(); Toasts.success(I18n.t("friends.requestSent")); refresh();
            }, error -> { if (!active) return; request.setDisable(false); showError(error); });
        });
        HBox top=new HBox(10,who,copy,Fx.spacer(),add,request); top.setAlignment(Pos.CENTER_LEFT);
        Label serverLabel=Fx.label(I18n.t("friends.connectedServer",id.server()),"faint","small"); serverLabel.setWrapText(true);
        Button disconnect=Fx.button(I18n.t("friends.disconnect"),null,"ghost");
        disconnect.setOnAction(e -> Modal.confirm(I18n.t("friends.disconnect"),I18n.t("friends.disconnectWarning"),
                I18n.t("friends.disconnect"),true,() -> {
                    try { client.forget(); window.showFriends(); }
                    catch (IOException ex) { showError(ex); }
                }));
        HBox serverRow=new HBox(8,serverLabel,Fx.spacer(),disconnect); serverRow.setAlignment(Pos.CENTER_LEFT);
        incoming=new VBox(5); outgoing=new VBox(5);
        requestsScroll=new ScrollPane(new VBox(5,incoming,outgoing)); requestsScroll.setFitToWidth(true);
        requestsScroll.setPrefViewportHeight(100); requestsScroll.setMaxHeight(120);
        requestsScroll.setVisible(false); requestsScroll.setManaged(false);
        friends=new ListView<>(); friends.setId("friends-list"); friends.setPrefWidth(225); friends.setMinWidth(180);
        friends.getSelectionModel().selectedItemProperty().addListener((o,old,item) -> {
            renderedPeer=""; renderedMessages=List.of(); updateButtons(); refresh();
        });
        Button remove=Fx.button(I18n.t("friends.remove"),null,"ghost");
        remove.disableProperty().bind(friends.getSelectionModel().selectedItemProperty().isNull());
        remove.setOnAction(e -> {
            FriendsClient.Friend peer=friends.getSelectionModel().getSelectedItem();
            if (peer==null) return;
            Modal.confirm(I18n.t("friends.remove"), I18n.t("friends.removeWarning",peer.name()), I18n.t("friends.remove"), true, () -> {
                Fx.async(() -> { client.removeFriend(peer.id()); return null; }, unused -> { if (active) refresh(); }, error -> { if (active) showError(error); });
            });
        });
        VBox left=new VBox(8,Fx.label(I18n.t("friends.list"),"h3"),friends,remove); VBox.setVgrow(friends,Priority.ALWAYS);
        left.setMinWidth(180); left.setPrefWidth(225);
        messages=new VBox(8); messages.setPadding(new Insets(8));
        messageScroll=new ScrollPane(messages); messageScroll.setFitToWidth(true); VBox.setVgrow(messageScroll,Priority.ALWAYS);
        input=new TextField(); input.setPromptText(I18n.t("friends.messageHint")); HBox.setHgrow(input,Priority.ALWAYS);
        send=Fx.button(I18n.t("friends.send"),null,"primary"); send.setOnAction(e -> send()); input.setOnAction(e -> send());
        upload=Fx.button(I18n.t("friends.attach"),Icons.ADD,"ghost"); upload.setOnAction(e -> upload());
        HBox composer=new HBox(8,input,upload,send); composer.setAlignment(Pos.CENTER_LEFT);
        VBox chat=new VBox(8,Fx.label(I18n.t("friends.chat"),"h3"),messageScroll,composer); HBox.setHgrow(chat,Priority.ALWAYS);
        HBox body=new HBox(14,left,chat); VBox.setVgrow(body,Priority.ALWAYS);
        status=Fx.label(I18n.t("friends.connecting"),"faint","small"); status.setWrapText(true);
        Label privacy=Fx.label(I18n.t("friends.chatPrivacy"),"faint","small"); privacy.setWrapText(true);
        content.getChildren().setAll(top,serverRow,requestsScroll,body,status,privacy);
        updateButtons(); polling.play(); refresh();
    }
    private void updateButtons() {
        boolean selected=friends != null && friends.getSelectionModel().getSelectedItem()!=null;
        if (input!=null) input.setDisable(!selected);
        if (send!=null) send.setDisable(!selected || sending);
        if (upload!=null) upload.setDisable(!selected || uploading);
    }
    private void refresh() {
        if (!active || client==null || friends==null) return;
        if (fetching) { refreshAgain=true; return; }
        fetching=true;
        FriendsClient.Friend selected=friends.getSelectionModel().getSelectedItem();
        String peer=selected==null ? null : selected.id();
        Fx.async(() -> new Snapshot(client.directory(),peer,peer==null ? List.of() : client.messages(peer)), snapshot -> {
            fetching=false; if (!active) return;
            status.setText(I18n.t(uploading ? "friends.uploading" : "friends.online"));
            incoming.getChildren().clear();
            for (FriendsClient.Friend f:snapshot.directory().incoming()) {
                Label label=Fx.label(I18n.t("friends.requestFrom",f.name(),f.id()),"dim");
                Button accept=Fx.button(I18n.t("friends.accept"),null,"ghost");
                accept.setOnAction(e -> {
                    accept.setDisable(true);
                    Fx.async(() -> { client.acceptFriend(f.id()); return null; }, unused -> { if (active) refresh(); }, error -> { if (active) { accept.setDisable(false); showError(error); } });
                });
                Button decline=Fx.button(I18n.t("friends.decline"),null,"ghost");
                decline.setOnAction(e -> {
                    decline.setDisable(true);
                    Fx.async(() -> { client.declineFriend(f.id()); return null; }, unused -> { if (active) refresh(); }, error -> { if (active) { decline.setDisable(false); showError(error); } });
                });
                HBox row=new HBox(10,label,accept,decline); row.setAlignment(Pos.CENTER_LEFT); incoming.getChildren().add(row);
            }
            outgoing.getChildren().clear();
            for (FriendsClient.Friend f:snapshot.directory().outgoing()) {
                Label label=Fx.label(I18n.t("friends.requestTo",f.name(),f.id()),"faint","small");
                Button cancel=Fx.button(I18n.t("friends.cancelRequest"),null,"ghost");
                cancel.setOnAction(e -> {
                    cancel.setDisable(true);
                    Fx.async(() -> { client.cancelRequest(f.id()); return null; }, unused -> { if (active) refresh(); }, error -> { if (active) { cancel.setDisable(false); showError(error); } });
                });
                HBox row=new HBox(10,label,cancel); row.setAlignment(Pos.CENTER_LEFT); outgoing.getChildren().add(row);
            }
            boolean hasRequests=!snapshot.directory().incoming().isEmpty() || !snapshot.directory().outgoing().isEmpty();
            requestsScroll.setVisible(hasRequests); requestsScroll.setManaged(hasRequests);
            List<FriendsClient.Friend> list=snapshot.directory().friends();
            if (!friends.getItems().equals(list)) {
                friends.getItems().setAll(list);
                if (peer!=null) list.stream().filter(f -> f.id().equals(peer)).findFirst().ifPresent(f -> friends.getSelectionModel().select(f));
            }
            FriendsClient.Friend current=friends.getSelectionModel().getSelectedItem();
            if (current==null) { messages.getChildren().setAll(Fx.label(I18n.t("friends.select"),"dim")); renderedPeer=""; renderedMessages=List.of(); }
            else if (current.id().equals(snapshot.peer()) && (!current.id().equals(renderedPeer) || !snapshot.messages().equals(renderedMessages))) {
                renderMessages(current,snapshot.messages());
            }
            updateButtons();
            if (refreshAgain) { refreshAgain=false; refresh(); }
        }, error -> {
            fetching=false; if (!active) return;
            status.setText(I18n.t("friends.offline",describeError(error)));
            if (refreshAgain) refreshAgain=false;
        });
    }
    private record Snapshot(FriendsClient.Directory directory, String peer, List<FriendsClient.Message> messages) {}
    private void renderMessages(FriendsClient.Friend peer,List<FriendsClient.Message> items) {
        renderedPeer=peer.id(); renderedMessages=items; messages.getChildren().clear();
        if (items.isEmpty()) messages.getChildren().add(Fx.label(I18n.t("friends.noMessages"),"dim"));
        for (FriendsClient.Message message:items) {
            String from=message.sender().equals(client.identity().id()) ? I18n.t("friends.you") : peer.name();
            Label author=Fx.label(from,"h3");
            VBox bubble=new VBox(4,author); bubble.getStyleClass().add("card-flat"); bubble.setPadding(new Insets(8));
            if (!message.text().isBlank()) { Label text=Fx.label(message.text()); text.setWrapText(true); bubble.getChildren().add(text); }
            if (message.fileId()!=null) {
                Label file=Fx.label(I18n.t("friends.file",dev.nexus.launcher.core.FileUtil.humanBytes(message.size())),"dim");
                Button save=Fx.button(I18n.t("friends.download"),Icons.DOWNLOAD,"ghost");
                save.setOnAction(e -> download(message,save)); bubble.getChildren().addAll(file,save);
            } else if (message.size()>0) bubble.getChildren().add(Fx.label(I18n.t("friends.expired"),"faint"));
            messages.getChildren().add(bubble);
        }
        javafx.application.Platform.runLater(() -> { if (active) messageScroll.setVvalue(1.0); });
    }
    private void send() {
        FriendsClient.Friend peer=friends.getSelectionModel().getSelectedItem(); String text=input.getText();
        if (peer==null || text.isBlank() || sending) return;
        if (text.length()>4000) { Toasts.error(I18n.t("friends.tooLong")); return; }
        sending=true; updateButtons();
        Fx.async(() -> { client.send(peer.id(),text); return null; }, unused -> {
            sending=false; if (!active) return; if (input.getText().equals(text)) input.clear(); updateButtons(); refresh();
        }, error -> { sending=false; if (!active) return; updateButtons(); showError(error); });
    }
    private void upload() {
        FriendsClient.Friend peer=friends.getSelectionModel().getSelectedItem(); if (peer==null || uploading) return;
        FileChooser picker=new FileChooser(); picker.setTitle(I18n.t("friends.pickZip"));
        picker.getExtensionFilters().add(new FileChooser.ExtensionFilter("ZIP", "*.zip"));
        File file=picker.showOpenDialog(window.stage()); if (file==null) return;
        Modal.confirm(I18n.t("friends.attach"),I18n.t("friends.uploadWarning",peer.name(),file.getName()),I18n.t("friends.attach"),false,() -> {
            uploading=true; updateButtons(); status.setText(I18n.t("friends.uploading"));
            Fx.async(() -> { client.upload(peer.id(),file.toPath()); return null; }, unused -> {
                uploading=false; if (!active) return; updateButtons(); Toasts.success(I18n.t("friends.uploaded")); refresh();
            }, error -> { uploading=false; if (!active) return; updateButtons(); showError(error); });
        });
    }
    private void download(FriendsClient.Message message,Button button) {
        FileChooser picker=new FileChooser(); picker.setTitle(I18n.t("friends.download"));
        picker.getExtensionFilters().add(new FileChooser.ExtensionFilter("ZIP", "*.zip"));
        picker.setInitialFileName("nexus-pack-"+message.fileId().substring(0,8)+".zip");
        File file=picker.showSaveDialog(window.stage()); if (file==null) return;
        button.setDisable(true); status.setText(I18n.t("friends.downloading"));
        Fx.async(() -> { client.download(message,file.toPath()); return null; }, unused -> {
            if (!active) return; button.setDisable(false); status.setText(I18n.t("friends.online"));
            Modal.message(I18n.t("friends.downloadedTitle"),I18n.t("friends.downloaded",file.getAbsolutePath()));
        }, error -> { if (!active) return; button.setDisable(false); showError(error); });
    }
    private static String describeError(Throwable error) {
        if (error instanceof FriendsClient.ServiceException service) {
            String code=service.code();
            if (I18n.has("friends.service."+code)) return I18n.t("friends.service."+code);
        }
        return Fx.errorText(error);
    }
    private void showError(Throwable error) { Modal.message(I18n.t("friends.error"), describeError(error)); }
    @Override public void onHide() { active=false; polling.stop(); }
}
