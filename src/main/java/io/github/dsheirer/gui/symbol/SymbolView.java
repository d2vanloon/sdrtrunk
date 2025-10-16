package io.github.dsheirer.gui.symbol;

import io.github.dsheirer.module.decode.dmr.sync.visualizer.ISyncResultsListener;
import javafx.application.Platform;
import javafx.scene.chart.NumberAxis;
import javafx.scene.chart.ScatterChart;
import javafx.scene.chart.XYChart;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;

/**
 * Chart display for received QPSK symbols
 */
public class SymbolView extends VBox implements ISyncResultsListener
{
    private static final int SYMBOL_QUEUE_SIZE = 500;
    private static final int SYMBOL_DISPLAY_COUNT = 4800;
    private final float[] mSymbolQueue = new float[SYMBOL_QUEUE_SIZE];
    private int mSymbolQueuePointer = 0;
    private int mChartSymbolPointer = 0;
    private final NumberAxis mSymbolTiming = new NumberAxis();
    private final NumberAxis mSymbolPhase = new NumberAxis(-Math.PI, Math.PI, Math.PI / 2);
    private final XYChart.Series<Number, Number> mSymbolSeries = new XYChart.Series<>();
    private final XYChart.Series<Number, Number> mSymbolSeriesMarker = new XYChart.Series<>();
    private final ScatterChart<Number, Number> mSymbolChart = new ScatterChart<>(mSymbolTiming, mSymbolPhase);

    /**
     * Constructs an instance
     * @param axisLabel to display on the chart
     */
    public SymbolView(String axisLabel)
    {
        mSymbolSeries.setName(axisLabel);

        for(int x = 0; x < SYMBOL_DISPLAY_COUNT; x++)
        {
            mSymbolSeries.getData().add(new XYChart.Data<>(x, 0));
        }

        mSymbolChart.getData().add(mSymbolSeries);
        mSymbolChart.setMaxHeight(Double.MAX_VALUE);
        mSymbolChart.setMaxWidth(Double.MAX_VALUE);
        VBox.setVgrow(mSymbolChart, Priority.ALWAYS);
        getChildren().add(mSymbolChart);
    }

    @Override
    public void symbol(float symbol)
    {
        mSymbolQueue[mSymbolQueuePointer++] = symbol;

        //Flush the queued symbols to the chart when the queue is full
        if(mSymbolQueuePointer == SYMBOL_QUEUE_SIZE)
        {
            float[] symbolDataCopy = Arrays.copyOf(mSymbolQueue, mSymbolQueue.length);

            //Execute the chart data update on the JavaFX UI thread
            Platform.runLater(() ->
            {
                for(float v : symbolDataCopy)
                {
                    mSymbolSeries.getData().get(mChartSymbolPointer++).setYValue(v);
                    mChartSymbolPointer %= SYMBOL_DISPLAY_COUNT;
                }

                mSymbolQueuePointer = 0;
            });
        }
    }

    @Override
    public void receive(float[] symbols, float[] sync, float[] samples, float[] syncIntervals, float equalizerBalance, float equalizerGain, String label, CountDownLatch release)
    {
        //Ignored
    }
}
