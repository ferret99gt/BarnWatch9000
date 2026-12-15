package com.barnwatch9000;

import javafx.application.Platform;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

public abstract class FxTest
{
    @BeforeAll
    public static void startFx()
    {
        Platform.startup(() -> Platform.setImplicitExit(false));
    }

    @AfterAll
    public static void stopFx()
    {
        Platform.exit();
    }

    protected static <T> T onFx(Callable<T> action) throws Exception
    {
        FutureTask<T> task = new FutureTask<>(action);
        Platform.runLater(task);
        return task.get(10, TimeUnit.SECONDS);
    }
}
