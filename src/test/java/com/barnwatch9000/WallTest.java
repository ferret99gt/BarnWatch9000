package com.barnwatch9000;

import com.barnwatch9000.db.AppSettingsRepository;
import com.barnwatch9000.db.CameraDeviceRepository;
import com.barnwatch9000.db.Database;
import com.barnwatch9000.model.CameraDevice;
import com.barnwatch9000.model.GridLayoutPreset;
import com.barnwatch9000.player.VlcCameraTile;
import javafx.application.Platform;
import javafx.event.EventType;
import javafx.scene.control.ButtonType;
import javafx.scene.control.DialogPane;
import javafx.scene.control.ListView;
import javafx.scene.control.TextField;
import javafx.stage.Window;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.ScrollEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.StackPane;
import javafx.stage.Stage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class WallTest extends FxTest
{
    private Connection database;
    private BarnWatch9000App app;
    private Stage stage;
    private Scene scene;
    private GridPane grid;
    private HBox controls;

    @BeforeEach
    void openWall() throws Exception
    {
        database = DriverManager.getConnection("jdbc:sqlite::memory:");
        Database.initialize(database);
        var devices = new CameraDeviceRepository(database);
        for (int i = 0; i < 7; i++)
        {
            devices.save(new CameraDevice("id" + i, "Test " + i, "localhost", 554, "", "",
                    "/sub", "/main", false, false, i));
        }
        onFx(() -> {
            app = new BarnWatch9000App();
            app.initializeDatabase(database);
            stage = new Stage();
            stage.setOpacity(0);
            app.showWall(stage);
            scene = stage.getScene();
            var root = (BorderPane) scene.getRoot();
            grid = (GridPane) ((StackPane) root.getCenter()).getChildren().getFirst();
            controls = (HBox) root.getBottom();
            return null;
        });
    }

    @AfterEach
    void closeWall() throws Exception
    {
        onFx(() -> {
            app.stop();
            ((Stage) scene.getWindow()).hide();
            stage.hide();
            return null;
        });
        assertTrue(database.isClosed());
    }

    @Test
    void focusedPagingReturnsToTheOriginalGridPage() throws Exception
    {
        onFx(() -> {
            assertTrue(button("<").isDisabled());
            button(">").fire();
            assertTrue(button(">").isDisabled());
            assertEquals(3, tiles().size());
            var tile = tiles().getFirst();
            assertEquals("id4", tile.device().id());
            assertFalse(tile.mainStream());
            tile.interactionLayer().fireEvent(mouse(MouseEvent.MOUSE_CLICKED, 10, 10, 2));
            assertEquals(1, tiles().size());
            assertTrue(tiles().getFirst().mainStream());
            button(">").fire();
            assertEquals("id5", tiles().getFirst().device().id());
            button("Back To Grid").fire();
            assertEquals("id4", tiles().getFirst().device().id());
            assertFalse(tiles().getFirst().mainStream());
            return null;
        });
    }

    @Test
    void layoutChangeAndTheaterRoundTripRetainVisibleTiles() throws Exception
    {
        onFx(() -> {
            var firstPage = tiles();
            chooseLayout(GridLayoutPreset.BIG_SIX);
            assertEquals(firstPage, tiles().subList(0, 4));
            assertEquals(6, tiles().size());
            assertEquals(GridLayoutPreset.BIG_SIX, new AppSettingsRepository(database).loadSelectedLayout().orElseThrow());
            button("Fullscreen").fire();
            assertNotSame(stage, scene.getWindow());
            button("Fullscreen").fire();
            assertSame(stage, scene.getWindow());
            assertEquals(firstPage, tiles().subList(0, 4));
            return null;
        });
    }

    @Test
    void draggingAcrossSpansReusesBothTilesAndUpdatesTheNextDrag() throws Exception
    {
        onFx(() -> {
            chooseLayout(GridLayoutPreset.BIG_SIX);
            var original = tiles();
            drag(original.get(0), original.get(1));
            assertSame(original.get(0), tiles().get(1));
            assertSame(original.get(1), tiles().get(0));
            drag(original.get(0), original.get(2));
            assertSame(original.get(0), tiles().get(2));
            assertEquals(List.of("id1", "id2", "id0", "id3", "id4", "id5", "id6"),
                    new CameraDeviceRepository(database).listAll().stream().map(CameraDevice::id).toList());
            return null;
        });
    }

    @Test
    void editingAndDeletingOnPageTwoOnlyReplacesAffectedCameras() throws Exception
    {
        onFx(() -> {
            button(">").fire();
            var original = tiles();
            withDialog(stage, () -> button("Devices").fire(), manager -> {
                var root = manager.getScene().getRoot();
                var list = (ListView<?>) root.lookup(".list-view");
                list.getSelectionModel().select(4);
                withDialog(manager, () -> dialogButton(manager, "Edit").fire(), editor -> {
                    var pane = (DialogPane) editor.getScene().getRoot();
                    var fields = ((GridPane) pane.getContent()).getChildren().stream()
                            .filter(TextField.class::isInstance).map(TextField.class::cast).toList();
                    assertEquals("Test 4", fields.getFirst().getText());
                    fields.getFirst().setText("  New barn  ");
                    fields.get(4).setText(" secret ");
                    dialogButton(editor, "Save").fire();
                });
                assertEquals("New barn", tiles().getFirst().device().name());
                assertEquals(" secret ", tiles().getFirst().device().password());
                assertNotSame(original.getFirst(), tiles().getFirst());
                assertSame(original.get(1), tiles().get(1));
                list.getSelectionModel().select(4);
                withDialog(manager, () -> dialogButton(manager, "Delete").fire(), confirm -> {
                    var pane = (DialogPane) confirm.getScene().getRoot();
                    ((Button) pane.lookupButton(ButtonType.YES)).fire();
                });
                assertEquals(original.subList(1, 3), tiles());
            });
            assertEquals(6, new CameraDeviceRepository(database).listAll().size());
            return null;
        });
    }

    private static Button dialogButton(Window window, String text)
    {
        return window.getScene().getRoot().lookupAll(".button").stream()
                .filter(Button.class::isInstance).map(Button.class::cast)
                .filter(button -> text.equals(button.getText())).findFirst().orElseThrow();
    }

    // showAndWait runs a nested FX event loop. Propagate assertions to the test
    // thread and always dismiss the modal, including on an assertion failure.
    private static void withDialog(Window owner, Runnable open, Consumer<Stage> action)
    {
        var result = new CompletableFuture<Void>();
        Platform.runLater(() -> {
            Stage dialog = null;
            try
            {
                dialog = Window.getWindows().stream().filter(Stage.class::isInstance).map(Stage.class::cast)
                        .filter(window -> window.getOwner() == owner).findFirst().orElseThrow();
                dialog.setOpacity(0);
                action.accept(dialog);
                result.complete(null);
            }
            catch (Throwable ex)
            {
                result.completeExceptionally(ex);
            }
            finally
            {
                if (dialog != null)
                {
                    dialog.hide();
                }
            }
        });
        open.run();
        assertTrue(result.isDone());
        result.join();
    }

    @Test
    void zoomedPanAcrossTileBoundaryDoesNotPersistAnAccidentalReorder() throws Exception
    {
        onFx(() -> {
            var original = tiles();
            var first = original.getFirst();
            first.interactionLayer().fireEvent(new ScrollEvent(ScrollEvent.SCROLL, 10, 10, 10, 10,
                    false, false, false, false, false, false, 0, 40, 0, 40,
                    ScrollEvent.HorizontalTextScrollUnits.NONE, 0, ScrollEvent.VerticalTextScrollUnits.NONE, 0, 0, null));
            assertTrue(first.isZoomed());
            drag(first, original.get(1));
            assertEquals(original, tiles());
            assertEquals("id0", new CameraDeviceRepository(database).listAll().getFirst().id());
            assertTrue(first.getChildren().getFirst().getTranslateX() > 0);
            return null;
        });
    }

    private void drag(VlcCameraTile from, VlcCameraTile to)
    {
        scene.getRoot().applyCss();
        scene.getRoot().layout();
        var layer = from.interactionLayer();
        var point = to.interactionLayer().localToScene(20, 20);
        layer.fireEvent(mouse(MouseEvent.MOUSE_PRESSED, 10, 10, 1));
        layer.fireEvent(mouse(MouseEvent.MOUSE_DRAGGED, point.getX(), point.getY(), 1));
        layer.fireEvent(mouse(MouseEvent.MOUSE_RELEASED, point.getX(), point.getY(), 1));
    }

    private static MouseEvent mouse(EventType<MouseEvent> type, double x, double y, int count)
    {
        return new MouseEvent(type, x, y, x, y, MouseButton.PRIMARY, count,
                false, false, false, false, type != MouseEvent.MOUSE_RELEASED,
                false, false, false, false, false, null);
    }

    private void chooseLayout(GridLayoutPreset layout)
    {
        for (var node : controls.getChildren())
        {
            if (node instanceof ComboBox<?> box && box.getItems().contains(layout))
            {
                box.getSelectionModel().select(box.getItems().indexOf(layout));
                return;
            }
        }
        fail("Layout control missing");
    }

    private Button button(String name)
    {
        return controls.getChildren().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(button -> name.equals(button.getText())).findFirst().orElseThrow();
    }

    private List<VlcCameraTile> tiles()
    {
        return grid.getChildren().stream().filter(VlcCameraTile.class::isInstance).map(VlcCameraTile.class::cast).toList();
    }
}
