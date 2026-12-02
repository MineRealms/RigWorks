package cn.minerealms.rigworks.character.client;

import cn.minerealms.assimploader.AssimpLoader;
import cn.minerealms.assimploader.client.ui.FlatUi;
import cn.minerealms.assimploader.client.ui.LookDevNavigation;
import cn.minerealms.assimploader.client.ui.NativeFileDialogs;
import cn.minerealms.rigworks.RigWorksConfig;
import cn.minerealms.rigworks.character.importing.AvatarImportControl;
import cn.minerealms.rigworks.debug.RigWorksDiagnostics;
import cn.minerealms.rigworks.unity.graph.UnityAssetGraph;
import cn.minerealms.rigworks.unity.importing.UnityImportService;
import cn.minerealms.rigworks.unity.importing.UnityImportOptions;
import cn.minerealms.rigworks.unity.importing.UnityInspection;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Source inspection and conversion complete before normal Workbench avatar publication. */
public final class UnityImportScreen extends Screen {
    private enum View { AVATARS, DIAGNOSTICS, ASSETS }
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "RigWorks-unity-report"); thread.setDaemon(true); return thread;
    });
    private final List<Button> rows = new ArrayList<>();
    private UnityInspection inspection;
    private List<UnityAssetGraph.Asset> assets = List.of();
    private AvatarImportControl control = new AvatarImportControl();
    private AvatarImportControl reportControl;
    private View view = View.AVATARS;
    private boolean busy, saving, removed, converting, modelOnly;
    private int left, panelWidth, listY, footerY, first, selected = -1;
    private Button choose, save, convert, cancel, previous, next;
    private String notice = "No package selected";
    private Path report;

    public UnityImportScreen() { super(Component.literal("Unity import")); }

    @Override protected void init() {
        removed = false;
        panelWidth = Math.min(900, width - 32);
        left = (width - panelWidth) / 2;
        boolean compact = height < 360;
        int top = compact ? 40 : 62;
        listY = top + 106;
        footerY = height - (compact ? 28 : 42);
        LookDevNavigation.install(this, this::addRenderableWidget, RigWorksClientSetup.UNITY_IMPORT);
        int commandWidth = Math.min(150, (panelWidth - 46) / 3);
        choose = addRenderableWidget(FlatUi.button(left, top, commandWidth, 26, Component.literal("Open package"), button -> choosePackage()));
        save = addRenderableWidget(FlatUi.button(left + commandWidth + 6, top, commandWidth, 26,
                Component.literal("Save report"), button -> saveReport()));
        convert = addRenderableWidget(FlatUi.button(left + 2 * (commandWidth + 6), top, commandWidth, 26,
                Component.literal("Import avatar"), button -> convertAvatar()));
        cancel = addRenderableWidget(FlatUi.icon(left + panelWidth - 26, top, FlatUi.Icon.CLOSE,
                Component.literal("Cancel inspection"), button -> control.cancel()));
        int tabWidth = (panelWidth - 4) / 3;
        for (View tab : View.values()) {
            int x = left + tab.ordinal() * (tabWidth + 2);
            String label = switch (tab) { case AVATARS -> "Avatars"; case DIAGNOSTICS -> "Diagnostics"; case ASSETS -> "Assets"; };
            addRenderableWidget(FlatUi.choice(x, top + 42, tab == View.ASSETS ? left + panelWidth - x : tabWidth, 24,
                    Component.literal(label), () -> view == tab, button -> { view = tab; first = 0; updateRows(); }));
        }
        var mode = addRenderableWidget(FlatUi.toggle(left, top + 72, Math.min(220, panelWidth), 24,
                Component.literal("FBX content only"), () -> modelOnly,
                button -> { if (!busy && !saving) modelOnly = !modelOnly; }));
        mode.setTooltip(Tooltip.create(Component.literal("Exclude nested Prefabs and added objects/components; retain the direct Humanoid FBX and its property overrides")));
        rows.clear();
        int count = Math.max(0, Math.min(24, (footerY - listY - 30) / 26));
        for (int index = 0; index < count; index++) {
            int row = index;
            rows.add(addRenderableWidget(FlatUi.row(left, listY + 26 * index, panelWidth, 24, Component.empty(),
                    () -> view == View.AVATARS && first + row == selected, button -> {
                        if (view == View.AVATARS && !busy && !saving) { selected = first + row; updateRows(); updateButtons(); }
                    })));
        }
        previous = addRenderableWidget(FlatUi.icon(left, footerY, FlatUi.Icon.PREVIOUS,
                Component.literal("Previous entries"), button -> scroll(-rows.size())));
        next = addRenderableWidget(FlatUi.icon(left + 30, footerY, FlatUi.Icon.NEXT,
                Component.literal("Next entries"), button -> scroll(rows.size())));
        addRenderableWidget(FlatUi.icon(left + panelWidth - 26, footerY, FlatUi.Icon.CLOSE,
                Component.translatable("gui.done"), button -> onClose()));
        updateRows(); updateButtons();
    }

    private void choosePackage() {
        if (busy || saving) return;
        UnityImportOptions options;
        try { options = RigWorksConfig.CLIENT.unityImportOptions(); }
        catch (IllegalArgumentException error) { failed("Invalid Unity import limits", error); return; }
        releaseInspection();
        control = new AvatarImportControl(); busy = true; selected = -1; first = 0; report = null;
        notice = "Selecting Unity package";
        updateButtons(); updateRows();
        var client = minecraft;
        Path staging = client.gameDirectory.toPath().resolve("rigworks/cache/unity-staging");
        UnityImportService.inspectAsync(() -> NativeFileDialogs.openFile("Inspect Unity package", null,
                        List.of("*.unitypackage"), "Unity source asset package"), staging, options, control)
                .whenComplete((result, error) -> client.execute(() -> {
                    busy = false;
                    if (removed) { release(result); return; }
                    if (error != null) {
                        notice = control.progress().stage() == AvatarImportControl.Stage.CANCELLED ? "Inspection cancelled" : "Inspection failed: " + error.getMessage();
                    } else {
                        inspection = result;
                        assets = result == null ? List.of() : List.copyOf(result.graph().entries().values());
                        selected = result != null && result.graph().candidates().size() == 1 ? 0 : -1;
                        notice = result == null ? "No package selected" : "Select an avatar";
                    }
                    updateRows(); updateButtons();
                }));
    }

    private void convertAvatar() {
        if (inspection == null || busy || saving || selected < 0 || selected >= inspection.graph().candidates().size()) return;
        var current = inspection;
        var candidate = current.graph().candidates().get(selected);
        AssimpLoader.LOGGER.info("Unity avatar conversion started: source={} candidate={} guid={} fbxOnly={}",
                current.source(), candidate.assetPath(), candidate.guid(), modelOnly);
        control = new AvatarImportControl(); busy = true; converting = true;
        notice = "Converting avatar"; updateButtons();
        var client = minecraft;
        Path cache = client.gameDirectory.toPath().resolve("rigworks/cache/unity-avatars");
        UnityImportService.convertAsync(current, candidate, cache, 1.85, modelOnly, control).whenComplete((result, error) -> client.execute(() -> {
            busy = false; converting = false;
            if (removed) { releaseInspection(); return; }
            if (error != null) failed(control.isCancelled() ? "Conversion cancelled" : "Conversion failed", error);
            else {
                AssimpLoader.LOGGER.info("Unity avatar conversion completed: source={} candidate={} archive={} cacheHit={}",
                        current.source(), candidate.assetPath(), result.archive(), result.reused());
                RigWorksDiagnostics.debug("Unity avatar conversion handing off to Workbench: archive={}", result.archive());
                try {
                    LookDevNavigation.open(LookDevNavigation.EDIT);
                    if (!(client.screen instanceof cn.minerealms.assimploader.workbench.client.ModelWorkbenchScreen editor))
                        throw new IllegalStateException("Model Workbench did not open");
                    editor.importPath(result.archive(), RigWorksWorkbenchExtension.KEY);
                    notice = "Avatar sent to Workbench";
                } catch (RuntimeException failure) {
                    failed("Cannot open converted avatar " + result.archive(), failure);
                }
            }
            updateButtons();
        }));
    }

    private void saveReport() {
        if (inspection == null || busy || saving) return;
        saving = true;
        reportControl = new AvatarImportControl();
        Path target = minecraft.gameDirectory.toPath().resolve("rigworks/import-reports/unity-" + UUID.randomUUID() + ".json");
        var current = inspection;
        var candidate = selected >= 0 && selected < current.graph().candidates().size() ? current.graph().candidates().get(selected) : null;
        var operation = reportControl;
        var client = minecraft;
        updateButtons();
        CompletableFuture.runAsync(() -> {
            try { current.writeReport(target, candidate, operation); }
            catch (IOException error) { throw new java.io.UncheckedIOException(error); }
        }, IO).whenComplete((ignored, error) -> client.execute(() -> {
            saving = false;
            if (removed) return;
            if (error != null) failed("Cannot save Unity report", error);
            else { report = target; notice = "Report saved: " + target.getFileName(); }
            updateButtons();
        }));
    }

    private void failed(String message, Throwable error) {
        AssimpLoader.LOGGER.warn("{} source={}", message, inspection == null ? "unselected" : inspection.source(), error);
        notice = message + ": " + error.getMessage();
    }

    private void releaseInspection() {
        UnityInspection old = inspection; inspection = null; assets = List.of(); release(old);
    }

    private static void release(UnityInspection value) {
        if (value != null) IO.execute(() -> {
            try { value.close(); }
            catch (IOException error) { AssimpLoader.LOGGER.warn("Cannot clean Unity inspection source={}", value.source(), error); }
        });
    }

    private int rowCount() {
        if (inspection == null) return 0;
        return switch (view) {
            case AVATARS -> inspection.graph().candidates().size();
            case DIAGNOSTICS -> inspection.graph().diagnostics().size() + inspection.archive().warnings().size();
            case ASSETS -> assets.size();
        };
    }

    private void scroll(int amount) { first = Math.max(0, Math.min(Math.max(0, rowCount() - rows.size()), first + amount)); updateRows(); }

    private void updateRows() {
        int count = rowCount();
        first = Math.max(0, Math.min(Math.max(0, count - rows.size()), first));
        for (int index = 0; index < rows.size(); index++) {
            Button row = rows.get(index);
            int item = first + index;
            row.visible = item < count;
            if (!row.visible) continue;
            String label, tooltip;
            if (view == View.AVATARS) {
                var candidate = inspection.graph().candidates().get(item);
                label = candidate.rootName() + " / " + candidate.assetPath();
                tooltip = label + "\nGUID " + candidate.guid() + "\nfileID " + candidate.rootFileId()
                        + "\nDependencies: " + (candidate.dependenciesComplete() ? "resolved" : "incomplete")
                        + (candidate.needsUnityWorker() ? "\nSource semantics will be checked during conversion" : "") + "\n" + String.join("\n", candidate.reasons());
            } else if (view == View.ASSETS) {
                var asset = assets.get(item);
                label = asset.kind() + " / " + asset.entry().assetPath();
                tooltip = label + "\n" + asset.entry().guid() + "\n" + asset.entry().bytes() + " bytes / " + asset.objects().size() + " objects";
            } else if (item < inspection.graph().diagnostics().size()) {
                var diagnostic = inspection.graph().diagnostics().get(item);
                label = diagnostic.severity() + " / " + diagnostic.code() + " / " + diagnostic.assetPath();
                tooltip = label + "\n" + diagnostic.field() + "\n" + diagnostic.message();
            } else {
                label = inspection.archive().warnings().get(item - inspection.graph().diagnostics().size());
                tooltip = label;
            }
            row.setMessage(Component.literal(FlatUi.clip(font, label, panelWidth - 20)));
            row.setTooltip(Tooltip.create(Component.literal(tooltip)));
        }
        if (previous != null) previous.active = first > 0;
        if (next != null) next.active = first + rows.size() < count;
    }

    private void updateButtons() {
        if (choose == null) return;
        choose.active = !busy && !saving && !UnityImportService.busy();
        save.active = inspection != null && !busy && !saving;
        convert.active = inspection != null && selected >= 0 && !busy && !saving && !UnityImportService.busy();
        cancel.active = busy && control.progress().stage() != AvatarImportControl.Stage.CANCELLING;
    }

    @Override public void tick() { updateButtons(); }

    @Override public void removed() {
        removed = true; control.cancel();
        if (reportControl != null) reportControl.cancel();
        if (!converting) releaseInspection();
    }

    @Override public void onClose() { minecraft.setScreen(null); }

    //? if neoforge {
    /*
    @Override public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {}
    *///?}

    @Override public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(0, 0, width, height, FlatUi.BACKGROUND);
        LookDevNavigation.render(graphics, width);
        int top = height < 360 ? 40 : 62;
        String source = inspection == null ? "Unity package" : inspection.source().getFileName().toString();
        graphics.drawString(font, FlatUi.clip(font, source, panelWidth), left, top + 30, FlatUi.MUTED, false);
        String status = busy ? control.progress().detail() : saving ? "Writing report" : notice;
        graphics.fill(left, footerY - 21, left + panelWidth, footerY - 20, FlatUi.LINE);
        graphics.drawString(font, FlatUi.clip(font, status, panelWidth), left, footerY - 14,
                control.progress().stage() == AvatarImportControl.Stage.FAILED || notice.startsWith("Cannot") ? FlatUi.ERROR : FlatUi.MUTED, false);
        String count = rowCount() == 0 ? "0" : (first + 1) + "-" + Math.min(rowCount(), first + rows.size()) + " / " + rowCount();
        graphics.drawString(font, count, left + 68, footerY + 9, FlatUi.MUTED, false);
        if (rowCount() == 0) graphics.drawString(font, "No entries", left + 10, listY + 8, FlatUi.MUTED, false);
        super.render(graphics, mouseX, mouseY, partialTick);
        if (mouseX >= left && mouseX < left + panelWidth && mouseY >= footerY - 21 && mouseY < footerY - 2)
            graphics.renderTooltip(font, font.split(Component.literal(report == null ? status : report.toString()), panelWidth), mouseX, mouseY);
    }

}
