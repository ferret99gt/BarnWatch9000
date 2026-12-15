package com.barnwatch9000;

import com.barnwatch9000.db.AppSettingsRepository;
import com.barnwatch9000.db.CameraDeviceRepository;
import com.barnwatch9000.db.Database;
import com.barnwatch9000.model.CameraDevice;
import com.barnwatch9000.model.GridLayoutPreset;
import com.barnwatch9000.player.VlcCameraTile;
import com.barnwatch9000.player.VlcRuntime;
import com.barnwatch9000.player.VlcSupport;
import com.barnwatch9000.ptz.FoscamPtzController;
import com.barnwatch9000.ui.DeviceManagerDialog;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Label;
import javafx.scene.control.MenuItem;
import javafx.scene.input.KeyCode;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.RowConstraints;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.util.Duration;

import java.io.IOException;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class BarnWatch9000App extends Application
{
    private final ObservableList<CameraDevice> devices = FXCollections.observableArrayList();
    private final List<VlcCameraTile> activeTiles = new ArrayList<>();

    private final Timeline streamMonitor = new Timeline(new KeyFrame(Duration.seconds(1), event -> {
        long now = System.nanoTime();
        activeTiles.forEach(tile -> tile.checkForStall(now));
    }));
    private long presetRequest;
    private Connection connection;
    private CameraDeviceRepository deviceRepository;
    private AppSettingsRepository settingsRepository;
    private VlcRuntime vlcRuntime;

    private Stage primaryStage;
    private Stage theaterStage;
    private Scene appScene;
    private GridPane wallGrid;
    private ComboBox<GridLayoutPreset> layoutSelect;
    private Button previousPageButton;
    private Button nextPageButton;
    private Button backToGridButton;
    private ComboBox<String> ptzPresetSelect;
    private Button ptzGoButton;
    private Button ptzResetButton;
    private Label ptzZoomLabel;
    private Button ptzZoomOutButton;
    private Button ptzZoomInButton;
    private Label pageLabel;
    private Label statusLabel;

    private int currentPage;
    private CameraDevice focusedDevice;
    private GridLayoutPreset previousLayout = GridLayoutPreset.QUAD;
    private int previousPage;
    private boolean theaterMode;
    private double windowedX;
    private double windowedY;
    private double windowedWidth;
    private double windowedHeight;
    private boolean windowedMaximized;
    private boolean shuttingDown;
    private CameraDevice activePtzDevice;
    private CameraDevice activeZoomDevice;
    private static final double DRAG_THRESHOLD = 6.0;
    private static final double PTZ_DRAG_THRESHOLD = 18.0;
    private final Map<Integer, javafx.scene.Node> slotTargets = new HashMap<>();

    @Override
    public void start(Stage stage)
    {
        Platform.setImplicitExit(false);
        boolean smoke = getParameters().getRaw().equals(List.of("--smoke-test"));
        if (smoke)
        {
            // Never connect to configured cameras during a packaged verification run.
            if (System.getenv("BARNWATCH9000_DATA_DIR") == null ||
                    System.getenv("BARNWATCH9000_DATA_DIR").isBlank() || Files.exists(Database.dataDirectory()))
            {
                throw new IllegalStateException("Smoke test requires a fresh BARNWATCH9000_DATA_DIR.");
            }
            stage.setOpacity(0);
        }
        try
        {
            initializeDatabase(Database.open());
        }
        catch (SQLException ex)
        {
            if (smoke)
            {
                throw new IllegalStateException("Failed to initialize test database", ex);
            }
            showFatal("Failed to initialize database", ex.getMessage());
            requestApplicationExit();
            return;
        }

        if (VlcSupport.ensureAvailable())
        {
            try
            {
                vlcRuntime = new VlcRuntime();
            }
            catch (RuntimeException ex)
            {
                AppLog.error("Failed to initialize VLC runtime", ex);
            }
        }

        showWall(stage);
        if (smoke)
        {
            Platform.runLater(() -> finishSmokeTest(stage));
        }
    }

    private void finishSmokeTest(Stage stage)
    {
        try
        {
            if (!stage.isShowing() || vlcRuntime == null || wallGrid.getChildren().size() != previousLayout.capacity())
            {
                throw new IllegalStateException("Packaged camera wall did not initialize. " + VlcSupport.status());
            }
            Files.writeString(Database.dataDirectory().resolve("smoke.txt"),
                    AppVersion.CURRENT + " " + vlcRuntime.version());
        }
        catch (IOException ex)
        {
            AppLog.error("Failed to save smoke test result", ex);
        }
        finally
        {
            requestApplicationExit();
        }
    }

    void initializeDatabase(Connection database) throws SQLException
    {
        connection = database;
        Database.initialize(connection);
        deviceRepository = new CameraDeviceRepository(connection);
        settingsRepository = new AppSettingsRepository(connection);
        devices.setAll(deviceRepository.listAll());
    }

    void showWall(Stage stage)
    {
        primaryStage = stage;
        previousLayout = loadInitialLayout();
        appScene = createAppScene();
        stage.setTitle(AppVersion.displayName());
        stage.setScene(appScene);
        stage.setMinWidth(960);
        stage.setMinHeight(640);
        stage.setOnCloseRequest(event -> {
            event.consume();
            requestApplicationExit();
        });
        stage.focusedProperty().addListener((observable, wasFocused, isFocused) -> {
            if (!isFocused)
            {
                stopActivePtz();
                stopActiveZoom();
            }
        });
        stage.show();
        streamMonitor.setCycleCount(Timeline.INDEFINITE);
        streamMonitor.play();
        refreshWall();
    }

    private Scene createAppScene()
    {
        BorderPane root = new BorderPane();
        root.setStyle("-fx-background-color: linear-gradient(to bottom, #191b1f, #090b0e);");

        wallGrid = new GridPane();
        wallGrid.setHgap(3);
        wallGrid.setVgap(3);
        wallGrid.setPadding(new Insets(1, 2, 1, 2));
        wallGrid.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);

        StackPane center = new StackPane(wallGrid);
        center.setPadding(Insets.EMPTY);
        center.setAlignment(Pos.TOP_LEFT);
        root.setCenter(center);
        StackPane.setAlignment(wallGrid, Pos.TOP_LEFT);
        wallGrid.prefWidthProperty().bind(Bindings.max(0, center.widthProperty().subtract(8)));
        wallGrid.prefHeightProperty().bind(Bindings.max(0, center.heightProperty().subtract(4)));

        Button devicesButton = new Button("Devices");
        devicesButton.setOnAction(event -> openDeviceManager());

        layoutSelect = new ComboBox<>();
        layoutSelect.getItems().addAll(GridLayoutPreset.values());
        layoutSelect.setValue(previousLayout);
        layoutSelect.setOnAction(event -> {
            GridLayoutPreset newLayout = layoutSelect.getValue();
            if (newLayout == null)
            {
                return;
            }

            previousLayout = newLayout;
            persistSelectedLayout(newLayout);
            currentPage = 0;
            if (focusedDevice == null)
            {
                refreshWall();
            }
        });

        previousPageButton = new Button("<");
        previousPageButton.setOnAction(event -> {
            if (focusedDevice != null)
            {
                navigateFocused(-1);
            }
            else
            {
                currentPage--;
                refreshWall();
            }
        });

        nextPageButton = new Button(">");
        nextPageButton.setOnAction(event -> {
            if (focusedDevice != null)
            {
                navigateFocused(1);
            }
            else
            {
                currentPage++;
                refreshWall();
            }
        });

        pageLabel = new Label();
        pageLabel.setStyle("-fx-text-fill: #d6d0c4; -fx-font-size: 13px;");

        backToGridButton = new Button("Back To Grid");
        backToGridButton.setOnAction(event -> exitFocusMode());

        ptzPresetSelect = new ComboBox<>();
        ptzPresetSelect.setPrefWidth(180);
        ptzPresetSelect.setPromptText("Preset");
        ptzPresetSelect.setVisible(false);
        ptzPresetSelect.setManaged(false);

        ptzGoButton = new Button("Go");
        ptzGoButton.setVisible(false);
        ptzGoButton.setManaged(false);
        ptzGoButton.disableProperty().bind(ptzPresetSelect.getSelectionModel().selectedItemProperty().isNull());
        ptzGoButton.setOnAction(event -> {
            if (focusedDevice == null)
            {
                return;
            }
            String preset = ptzPresetSelect.getValue();
            if (preset != null && !preset.isBlank())
            {
                FoscamPtzController.goToPreset(focusedDevice, preset);
            }
        });

        ptzResetButton = new Button("Reset");
        ptzResetButton.setVisible(false);
        ptzResetButton.setManaged(false);
        ptzResetButton.setOnAction(event -> {
            if (focusedDevice != null)
            {
                FoscamPtzController.reset(focusedDevice);
            }
        });

        ptzZoomLabel = new Label("Zoom");
        ptzZoomLabel.setStyle("-fx-text-fill: #d6d0c4; -fx-font-size: 13px;");
        ptzZoomLabel.setVisible(false);
        ptzZoomLabel.setManaged(false);

        ptzZoomOutButton = new Button("-");
        ptzZoomOutButton.setVisible(false);
        ptzZoomOutButton.setManaged(false);
        configureZoomButton(ptzZoomOutButton, false);

        ptzZoomInButton = new Button("+");
        ptzZoomInButton.setVisible(false);
        ptzZoomInButton.setManaged(false);
        configureZoomButton(ptzZoomInButton, true);

        Button fullscreenButton = new Button("Fullscreen");
        fullscreenButton.setOnAction(event -> toggleFullScreen());

        statusLabel = new Label();
        statusLabel.setStyle("-fx-text-fill: #bfb8aa; -fx-font-size: 12px;");

        HBox controlsBar = new HBox(10,
                devicesButton,
                layoutSelect,
                previousPageButton,
                nextPageButton,
                pageLabel,
                backToGridButton,
                ptzPresetSelect,
                ptzGoButton,
                ptzResetButton,
                ptzZoomLabel,
                ptzZoomOutButton,
                ptzZoomInButton,
                spacer(),
                statusLabel,
                fullscreenButton);
        controlsBar.setPadding(new Insets(2, 4, 2, 4));
        controlsBar.setAlignment(Pos.CENTER_LEFT);
        root.setBottom(controlsBar);

        Scene scene = new Scene(root, 1280, 720, Color.BLACK);
        scene.addEventFilter(MouseEvent.MOUSE_RELEASED, event -> {
            stopActivePtz();
            stopActiveZoom();
        });
        scene.setOnKeyPressed(event -> {
            if (theaterMode && event.getCode() == KeyCode.ESCAPE)
            {
                exitTheaterMode();
                event.consume();
            }
        });
        return scene;
    }

    private GridLayoutPreset loadInitialLayout()
    {
        if (settingsRepository == null)
        {
            return GridLayoutPreset.QUAD;
        }

        try
        {
            return settingsRepository.loadSelectedLayout().orElse(GridLayoutPreset.QUAD);
        }
        catch (SQLException ex)
        {
            showError("Failed to load app settings", ex.getMessage());
            return GridLayoutPreset.QUAD;
        }
    }

    private void persistSelectedLayout(GridLayoutPreset layout)
    {
        if (settingsRepository == null)
        {
            return;
        }

        try
        {
            settingsRepository.saveSelectedLayout(layout);
        }
        catch (SQLException ex)
        {
            showError("Failed to save app settings", ex.getMessage());
        }
    }

    private void openDeviceManager()
    {
        try
        {
            DeviceManagerDialog.show(activeStage(), deviceRepository, this::reloadDevices);
        }
        catch (SQLException ex)
        {
            showError("Failed to open device manager", ex.getMessage());
        }
    }

    private void reloadDevices()
    {
        try
        {
            devices.setAll(deviceRepository.listAll());
            if (focusedDevice != null)
            {
                focusedDevice = devices.stream()
                        .filter(device -> device.id().equals(focusedDevice.id()))
                        .findFirst()
                        .orElse(null);
            }
            refreshWall();
        }
        catch (SQLException ex)
        {
            showError("Failed to reload devices", ex.getMessage());
        }
    }

    private void refreshWall()
    {
        stopActivePtz();
        stopActiveZoom();
        presetRequest++;
        Map<String, VlcCameraTile> reusable = new HashMap<>();
        for (VlcCameraTile tile : activeTiles)
        {
            reusable.put(tile.device().id(), tile);
        }
        activeTiles.clear();
        wallGrid.getChildren().clear();
        wallGrid.getColumnConstraints().clear();
        wallGrid.getRowConstraints().clear();
        slotTargets.clear();

        if (focusedDevice != null)
        {
            buildFocusedWall(reusable);
            reusable.values().forEach(VlcCameraTile::dispose);
            return;
        }

        GridLayoutPreset layout = layoutSelect.getValue();
        int totalPages = totalPages(layout);
        currentPage = clampPage(currentPage, totalPages);

        for (int column = 0; column < layout.columns(); column++)
        {
            ColumnConstraints cc = new ColumnConstraints();
            cc.setPercentWidth(100.0 / layout.columns());
            cc.setHgrow(Priority.ALWAYS);
            wallGrid.getColumnConstraints().add(cc);
        }

        for (int row = 0; row < layout.rows(); row++)
        {
            RowConstraints rc = new RowConstraints();
            rc.setPercentHeight(100.0 / layout.rows());
            rc.setVgrow(Priority.ALWAYS);
            wallGrid.getRowConstraints().add(rc);
        }

        int startIndex = currentPage * layout.capacity();
        for (int slot = 0; slot < layout.placements().size(); slot++)
        {
            GridLayoutPreset.TilePlacement placement = layout.placements().get(slot);
            int column = placement.column();
            int row = placement.row();
            if (startIndex + slot < devices.size())
            {
                CameraDevice device = devices.get(startIndex + slot);
                int globalIndex = startIndex + slot;
                VlcCameraTile tile = createGridTile(device, globalIndex, reusable);
                wallGrid.add(tile, column, row, placement.columnSpan(), placement.rowSpan());
                GridPane.setHgrow(tile, Priority.ALWAYS);
                GridPane.setVgrow(tile, Priority.ALWAYS);
                activeTiles.add(tile);
            }
            else
            {
                int emptyIndex = startIndex + slot;
                StackPane placeholder = createPlaceholder("Empty", emptyIndex);
                wallGrid.add(placeholder, column, row, placement.columnSpan(), placement.rowSpan());
                GridPane.setHgrow(placeholder, Priority.ALWAYS);
                GridPane.setVgrow(placeholder, Priority.ALWAYS);
            }
        }

        reusable.values().forEach(VlcCameraTile::dispose);
        previousPageButton.setDisable(currentPage <= 0);
        nextPageButton.setDisable(currentPage >= totalPages - 1);
        backToGridButton.setVisible(false);
        backToGridButton.setManaged(false);
        layoutSelect.setDisable(false);
        pageLabel.setText("Page " + (currentPage + 1) + " / " + totalPages);
        statusLabel.setText(buildStatus(layout.toString(), false));
        hidePtzControls();
    }

    private void buildFocusedWall(Map<String, VlcCameraTile> reusable)
    {
        ColumnConstraints cc = new ColumnConstraints();
        cc.setPercentWidth(100);
        cc.setHgrow(Priority.ALWAYS);
        wallGrid.getColumnConstraints().add(cc);

        RowConstraints rc = new RowConstraints();
        rc.setPercentHeight(100);
        rc.setVgrow(Priority.ALWAYS);
        wallGrid.getRowConstraints().add(rc);

        VlcCameraTile tile = tileFor(focusedDevice, true, reusable);
        configureTileInteractions(tile, 0, false, event -> {
            if (event.getClickCount() == 2)
            {
                exitFocusMode();
            }
        });
        wallGrid.add(tile, 0, 0);
        GridPane.setHgrow(tile, Priority.ALWAYS);
        GridPane.setVgrow(tile, Priority.ALWAYS);
        activeTiles.add(tile);

        int focusedIndex = focusedDeviceIndex();
        previousPageButton.setDisable(focusedIndex <= 0);
        nextPageButton.setDisable(focusedIndex < 0 || focusedIndex >= devices.size() - 1);
        pageLabel.setText(focusedIndex >= 0 ? "Focused " + (focusedIndex + 1) + " / " + devices.size() : "Focused");
        backToGridButton.setVisible(true);
        backToGridButton.setManaged(true);
        layoutSelect.setDisable(true);
        statusLabel.setText(buildStatus("1x1", true));
        updatePtzControls();
    }

    private void enterFocusMode(CameraDevice device)
    {
        previousLayout = layoutSelect.getValue();
        previousPage = currentPage;
        focusedDevice = device;
        refreshWall();
    }

    private void exitFocusMode()
    {
        focusedDevice = null;
        layoutSelect.setValue(previousLayout);
        currentPage = previousPage;
        refreshWall();
    }

    private void navigateFocused(int delta)
    {
        int focusedIndex = focusedDeviceIndex();
        if (focusedIndex < 0)
        {
            return;
        }

        int targetIndex = focusedIndex + delta;
        if (targetIndex < 0 || targetIndex >= devices.size())
        {
            return;
        }

        focusedDevice = devices.get(targetIndex);
        refreshWall();
    }

    private int focusedDeviceIndex()
    {
        if (focusedDevice == null)
        {
            return -1;
        }

        for (int i = 0; i < devices.size(); i++)
        {
            if (devices.get(i).id().equals(focusedDevice.id()))
            {
                return i;
            }
        }
        return -1;
    }

    private void updatePtzControls()
    {
        if (focusedDevice == null || !focusedDevice.ptzCapable())
        {
            hidePtzControls();
            return;
        }

        CameraDevice device = focusedDevice;
        ptzPresetSelect.getItems().clear();
        ptzPresetSelect.getSelectionModel().clearSelection();
        ptzPresetSelect.setPromptText("Loading presets...");
        ptzPresetSelect.setVisible(true);
        ptzPresetSelect.setManaged(true);
        ptzGoButton.setVisible(true);
        ptzGoButton.setManaged(true);
        ptzResetButton.setVisible(true);
        ptzResetButton.setManaged(true);
        boolean showOpticalZoom = focusedDevice.opticalZoomCapable();
        ptzZoomLabel.setVisible(showOpticalZoom);
        ptzZoomLabel.setManaged(showOpticalZoom);
        ptzZoomOutButton.setVisible(showOpticalZoom);
        ptzZoomOutButton.setManaged(showOpticalZoom);
        ptzZoomInButton.setVisible(showOpticalZoom);
        ptzZoomInButton.setManaged(showOpticalZoom);

        long request = presetRequest;
        FoscamPtzController.fetchPresets(device).thenAccept(presets -> Platform.runLater(() -> {
            if (shuttingDown || request != presetRequest)
            {
                return;
            }

            ptzPresetSelect.getItems().setAll(presets);
            ptzPresetSelect.getSelectionModel().clearSelection();
            ptzPresetSelect.setPromptText(presets.isEmpty() ? "No presets" : "Preset");
        }));
    }

    private void hidePtzControls()
    {
        ptzPresetSelect.getItems().clear();
        ptzPresetSelect.getSelectionModel().clearSelection();
        ptzPresetSelect.setPromptText("Preset");
        ptzPresetSelect.setVisible(false);
        ptzPresetSelect.setManaged(false);
        ptzGoButton.setVisible(false);
        ptzGoButton.setManaged(false);
        ptzResetButton.setVisible(false);
        ptzResetButton.setManaged(false);
        ptzZoomLabel.setVisible(false);
        ptzZoomLabel.setManaged(false);
        ptzZoomOutButton.setVisible(false);
        ptzZoomOutButton.setManaged(false);
        ptzZoomInButton.setVisible(false);
        ptzZoomInButton.setManaged(false);
    }

    private VlcCameraTile tileFor(CameraDevice device, boolean mainStream, Map<String, VlcCameraTile> reusable)
    {
        VlcCameraTile existing = reusable.remove(device.id());
        if (existing != null)
        {
            if (existing.mainStream() == mainStream && existing.device().withSortOrder(device.sortOrder()).equals(device))
            {
                return existing;
            }
            existing.dispose();
        }
        return new VlcCameraTile(device, mainStream, vlcRuntime);
    }

    private VlcCameraTile createGridTile(CameraDevice device, int globalIndex, Map<String, VlcCameraTile> reusable)
    {
        VlcCameraTile tile = tileFor(device, false, reusable);
        configureTileInteractions(tile, globalIndex, true, event -> {
            if (event.getClickCount() == 2)
            {
                enterFocusMode(device);
            }
        });
        registerSlotTarget(tile.interactionLayer(), globalIndex);
        return tile;
    }

    private StackPane createPlaceholder(String text, int targetIndex)
    {
        Label label = new Label(text);
        label.setStyle("-fx-font-size: 16px; -fx-text-fill: #8d887e;");
        StackPane pane = new StackPane(label);
        pane.setStyle("-fx-background-color: rgba(255,255,255,0.03); -fx-border-color: rgba(255,255,255,0.09);");
        registerSlotTarget(pane, targetIndex);
        return pane;
    }

    private void registerSlotTarget(javafx.scene.Node target, int targetIndex)
    {
        slotTargets.put(targetIndex, target);
    }

    private boolean reorderDevices(int sourceIndex, int targetIndex)
    {
        if (sourceIndex == targetIndex || sourceIndex < 0 || sourceIndex >= devices.size())
        {
            return false;
        }
        if (targetIndex < 0)
        {
            return false;
        }

        List<CameraDevice> reordered = new ArrayList<>(devices);
        if (targetIndex < reordered.size())
        {
            Collections.swap(reordered, sourceIndex, targetIndex);
        }
        else
        {
            CameraDevice moved = reordered.remove(sourceIndex);
            reordered.add(moved);
        }

        List<CameraDevice> normalized = new ArrayList<>(reordered.size());
        for (int i = 0; i < reordered.size(); i++)
        {
            normalized.add(reordered.get(i).withSortOrder(i));
        }

        try
        {
            deviceRepository.saveOrdering(normalized);
            devices.setAll(normalized);
            refreshWall();
            return true;
        }
        catch (SQLException ex)
        {
            showError("Failed to save device order", ex.getMessage());
            return false;
        }
    }

    private String buildStatus(String layoutLabel, boolean focused)
    {
        if (devices.isEmpty())
        {
            return "No devices configured";
        }
        return devices.size() + " devices  |  " + layoutLabel + (focused ? " main stream" : " sub streams");
    }

    private void releaseTiles()
    {
        stopActivePtz();
        stopActiveZoom();
        for (VlcCameraTile tile : activeTiles)
        {
            tile.dispose();
        }
        activeTiles.clear();
    }

    private void shutdown()
    {
        if (shuttingDown)
        {
            return;
        }
        shuttingDown = true;
        streamMonitor.stop();
        releaseTiles();
        if (vlcRuntime != null)
        {
            vlcRuntime.close();
            vlcRuntime = null;
        }
        FoscamPtzController.awaitStops();
        if (connection != null)
        {
            try
            {
                connection.close();
            }
            catch (SQLException ignored)
            {
            }
        }
    }

    private void requestApplicationExit()
    {
        shutdown();
        Platform.exit();
    }

    private static Region spacer()
    {
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        return spacer;
    }

    private static int clampPage(int page, int totalPages)
    {
        if (totalPages <= 0)
        {
            return 0;
        }
        return Math.max(0, Math.min(page, totalPages - 1));
    }

    private void showError(String title, String message)
    {
        Alert alert = new Alert(Alert.AlertType.ERROR);
        alert.initOwner(activeStage());
        alert.setTitle(title);
        alert.setHeaderText(null);
        alert.setContentText(message);
        alert.showAndWait();
    }

    private void showFatal(String title, String message)
    {
        Alert alert = new Alert(Alert.AlertType.ERROR);
        alert.setTitle(title);
        alert.setHeaderText(null);
        alert.setContentText(message);
        alert.showAndWait();
    }

    public static void main(String[] args)
    {
        AppLog.installGlobalHandler();
        launch(args);
    }

    @Override
    public void stop()
    {
        shutdown();
    }

    private void toggleFullScreen()
    {
        if (theaterMode)
        {
            exitTheaterMode();
        }
        else
        {
            enterTheaterMode();
        }
    }

    private void enterTheaterMode()
    {
        if (primaryStage == null)
        {
            return;
        }

        Screen screen = currentScreen(primaryStage);
        var bounds = screen.getBounds();

        windowedX = primaryStage.getX();
        windowedY = primaryStage.getY();
        windowedWidth = primaryStage.getWidth();
        windowedHeight = primaryStage.getHeight();
        windowedMaximized = primaryStage.isMaximized();

        if (theaterStage == null)
        {
            theaterStage = new Stage(StageStyle.UNDECORATED);
            theaterStage.setOnCloseRequest(event -> {
                event.consume();
                exitTheaterMode();
            });
            theaterStage.focusedProperty().addListener((observable, wasFocused, isFocused) -> {
                if (!isFocused)
                {
                    stopActivePtz();
                    stopActiveZoom();
                }
            });
        }

        theaterMode = true;

        primaryStage.hide();
        primaryStage.setScene(null);
        theaterStage.setOpacity(primaryStage.getOpacity());
        theaterStage.setScene(appScene);
        theaterStage.setX(bounds.getMinX());
        theaterStage.setY(bounds.getMinY());
        theaterStage.setWidth(bounds.getWidth());
        theaterStage.setHeight(bounds.getHeight());
        theaterStage.show();
        theaterStage.toFront();
        appScene.getRoot().requestFocus();
    }

    private void exitTheaterMode()
    {
        if (!theaterMode)
        {
            return;
        }

        theaterMode = false;
        if (theaterStage != null)
        {
            theaterStage.hide();
            theaterStage.setScene(null);
        }

        primaryStage.setScene(appScene);
        primaryStage.show();
        primaryStage.setX(windowedX);
        primaryStage.setY(windowedY);
        primaryStage.setWidth(windowedWidth);
        primaryStage.setHeight(windowedHeight);
        primaryStage.setMaximized(windowedMaximized);
        appScene.getRoot().requestFocus();
    }

    private Stage activeStage()
    {
        if (theaterMode && theaterStage != null)
        {
            return theaterStage;
        }
        return primaryStage;
    }

    private Screen currentScreen(Stage stage)
    {
        if (stage == null)
        {
            return Screen.getPrimary();
        }

        double x = stage.getX();
        double y = stage.getY();
        double width = Math.max(1, stage.getWidth());
        double height = Math.max(1, stage.getHeight());
        double centerX = x + (width / 2.0);
        double centerY = y + (height / 2.0);

        for (Screen screen : Screen.getScreensForRectangle(centerX, centerY, 1, 1))
        {
            return screen;
        }

        for (Screen screen : Screen.getScreensForRectangle(x, y, width, height))
        {
            return screen;
        }

        return Screen.getPrimary();
    }

    private void configureTileInteractions(VlcCameraTile tile, int globalIndex, boolean reorderEnabled, javafx.event.EventHandler<MouseEvent> clickHandler)
    {
        Region layer = tile.interactionLayer();
        ContextMenu menu = new ContextMenu();
        MenuItem reconnectItem = new MenuItem("Reconnect");
        reconnectItem.setOnAction(event -> tile.reconnect());
        menu.getItems().add(reconnectItem);

        final double[] pressSceneX = new double[1];
        final double[] pressSceneY = new double[1];
        final boolean[] panning = new boolean[1];
        final boolean[] swapArmed = new boolean[1];
        final boolean[] ptzDragging = new boolean[1];
        final FoscamPtzController.Direction[] activePtzDirection = {FoscamPtzController.Direction.NONE};
        boolean focusedPtzEnabled = !reorderEnabled && tile.device().ptzCapable();

        layer.setOnMousePressed(event -> {
            if (event.getButton() == MouseButton.SECONDARY)
            {
                menu.show(layer, event.getScreenX(), event.getScreenY());
                event.consume();
                return;
            }

            menu.hide();
            if (event.getButton() != MouseButton.PRIMARY)
            {
                return;
            }

            pressSceneX[0] = event.getSceneX();
            pressSceneY[0] = event.getSceneY();
            swapArmed[0] = false;
            ptzDragging[0] = false;
            activePtzDirection[0] = FoscamPtzController.Direction.NONE;
            if (tile.isZoomed())
            {
                tile.beginPan(event.getSceneX(), event.getSceneY());
                panning[0] = true;
            }
            else if (focusedPtzEnabled)
            {
                panning[0] = false;
                ptzDragging[0] = true;
            }
            else
            {
                panning[0] = false;
            }
        });

        layer.setOnMouseDragged(event -> {
            if (!event.isPrimaryButtonDown())
            {
                return;
            }

            if (panning[0])
            {
                tile.panTo(event.getSceneX(), event.getSceneY());
                event.consume();
                return;
            }

            if (ptzDragging[0])
            {
                FoscamPtzController.Direction direction = resolvePtzDirection(
                        event.getSceneX() - pressSceneX[0],
                        event.getSceneY() - pressSceneY[0]);
                if (direction != activePtzDirection[0])
                {
                    if (direction == FoscamPtzController.Direction.NONE)
                    {
                        stopActivePtz();
                    }
                    else
                    {
                        moveActivePtz(tile.device(), direction);
                    }
                    activePtzDirection[0] = direction;
                }
                event.consume();
                return;
            }

            if (!reorderEnabled || swapArmed[0])
            {
                return;
            }

            double dx = event.getSceneX() - pressSceneX[0];
            double dy = event.getSceneY() - pressSceneY[0];
            if (Math.hypot(dx, dy) < DRAG_THRESHOLD)
            {
                return;
            }
            swapArmed[0] = true;
            event.consume();
        });

        layer.setOnMouseReleased(event -> {
            if (panning[0])
            {
                tile.endPan();
            }
            if (ptzDragging[0])
            {
                stopActivePtz();
            }
            if (swapArmed[0] && reorderEnabled)
            {
                Integer targetIndex = findTargetIndex(event.getSceneX(), event.getSceneY());
                if (targetIndex != null && targetIndex != globalIndex)
                {
                    reorderDevices(globalIndex, targetIndex);
                }
            }
            panning[0] = false;
            ptzDragging[0] = false;
            activePtzDirection[0] = FoscamPtzController.Direction.NONE;
            swapArmed[0] = false;
        });

        layer.setOnMouseClicked(event -> {
            if (event.getButton() == MouseButton.SECONDARY)
            {
                return;
            }
            menu.hide();
            clickHandler.handle(event);
        });
    }

    private void moveActivePtz(CameraDevice device, FoscamPtzController.Direction direction)
    {
        if (activePtzDevice != null && !activePtzDevice.id().equals(device.id()))
        {
            FoscamPtzController.stop(activePtzDevice);
        }
        activePtzDevice = device;
        FoscamPtzController.move(device, direction);
    }

    private void stopActivePtz()
    {
        CameraDevice device = activePtzDevice;
        activePtzDevice = null;
        if (device != null)
        {
            FoscamPtzController.stop(device);
        }
    }

    private void configureZoomButton(Button button, boolean zoomIn)
    {
        button.setOnMousePressed(event -> {
            if (event.getButton() == MouseButton.PRIMARY)
            {
                startActiveZoom(zoomIn);
            }
        });
        button.setOnMouseReleased(event -> stopActiveZoom());
        button.setOnKeyPressed(event -> {
            if (event.getCode() == KeyCode.SPACE || event.getCode() == KeyCode.ENTER)
            {
                startActiveZoom(zoomIn);
            }
        });
        button.setOnKeyReleased(event -> {
            if (event.getCode() == KeyCode.SPACE || event.getCode() == KeyCode.ENTER)
            {
                stopActiveZoom();
            }
        });
    }

    private void startActiveZoom(boolean zoomIn)
    {
        CameraDevice device = focusedDevice;
        if (device == null || !device.opticalZoomCapable())
        {
            return;
        }
        if (activeZoomDevice != null)
        {
            return;
        }
        activeZoomDevice = device;
        FoscamPtzController.startZoom(device, zoomIn);
    }

    private void stopActiveZoom()
    {
        CameraDevice device = activeZoomDevice;
        activeZoomDevice = null;
        if (device != null)
        {
            FoscamPtzController.stopZoom(device);
        }
    }

    private int totalPages(GridLayoutPreset layout)
    {
        return Math.max(1, (int) Math.ceil(devices.size() / (double) layout.capacity()));
    }

    private Integer findTargetIndex(double sceneX, double sceneY)
    {
        for (Map.Entry<Integer, javafx.scene.Node> entry : slotTargets.entrySet())
        {
            javafx.scene.Node node = entry.getValue();
            if (node.getScene() == null)
            {
                continue;
            }
            var bounds = node.localToScene(node.getBoundsInLocal());
            if (bounds.contains(sceneX, sceneY))
            {
                return entry.getKey();
            }
        }
        return null;
    }

    private static FoscamPtzController.Direction resolvePtzDirection(double deltaX, double deltaY)
    {
        if (Math.hypot(deltaX, deltaY) < PTZ_DRAG_THRESHOLD)
        {
            return FoscamPtzController.Direction.NONE;
        }

        double reversedX = -deltaX;
        double reversedY = -deltaY;
        if (Math.abs(reversedX) >= Math.abs(reversedY))
        {
            return reversedX >= 0 ? FoscamPtzController.Direction.RIGHT : FoscamPtzController.Direction.LEFT;
        }
        return reversedY >= 0 ? FoscamPtzController.Direction.DOWN : FoscamPtzController.Direction.UP;
    }

}
