/*
 * *****************************************************************************
 * Copyright (C) 2014-2025 Dennis Sheirer
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>
 * ****************************************************************************
 */

package io.github.dsheirer.module.decode.p25.phase1.soft;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.bits.IntField;
import io.github.dsheirer.dsp.filter.interpolator.LinearInterpolator;
import io.github.dsheirer.dsp.symbol.Dibit;
import io.github.dsheirer.dsp.symbol.DibitDelayLine;
import io.github.dsheirer.dsp.symbol.DibitToByteBufferAssembler;
import io.github.dsheirer.edac.bch.BCH_63_16_23_P25;
import io.github.dsheirer.module.decode.FeedbackDecoder;
import io.github.dsheirer.module.decode.dmr.sync.visualizer.SyncResultsViewer;
import io.github.dsheirer.module.decode.p25.phase1.Modulation;
import io.github.dsheirer.module.decode.p25.phase1.P25P1DataUnitID;
import io.github.dsheirer.module.decode.p25.phase1.sync.P25P1SoftSyncDetector;
import io.github.dsheirer.module.decode.p25.phase1.sync.P25P1SoftSyncDetectorFactory;
import io.github.dsheirer.module.decode.p25.phase1.sync.P25P1SyncDetector;
import io.github.dsheirer.sample.Listener;
import io.github.dsheirer.source.SourceEvent;
import java.nio.ByteBuffer;
import java.text.DecimalFormat;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import org.apache.commons.math3.stat.descriptive.moment.StandardDeviation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class P25P1SoftSymbolProcessor
{
    private static final Logger LOGGER = LoggerFactory.getLogger(P25P1SoftSymbolProcessor.class);
    private static final DecimalFormat DF = new DecimalFormat(" 0.000000;-0.000000");
    private static final DecimalFormat DF2 = new DecimalFormat(" 0.00;-0.00");
    private static final double SYMBOL_TIMING_ADJUSTMENT = 0.1d;
    private static final float EQUALIZER_LOOP_GAIN = 0.15f;
    private static final float EQUALIZER_MAXIMUM_GAIN = 1.35f;
    private static final float EQUALIZER_RECALIBRATE_THRESHOLD = (float)(Math.PI / 8.0);
    private static final float HALF_PI = (float)(Math.PI / 2.0);
    private static final float SOFT_SYMBOL_QUADRANT_BOUNDARY = (float)(Math.PI / 2.0);
    private static final float SYNC_THRESHOLD_DETECTION = 60;
    private static final float SYNC_THRESHOLD_OPTIMIZED = 80;
    private static final float SYNC_THRESHOLD_EQUALIZED = 110;
    private static final float TWO_PI = (float)(Math.PI * 2.0);
    private static final float[] SYNC_PATTERN_SYMBOLS = P25P1SyncDetector.syncPatternToSymbols();
    private static final int BUFFER_WORKSPACE_LENGTH = 1024;
    private static final int DIBIT_LENGTH_NID = 33; //32 dibits (64 bits) +1 status
    private static final int DIBIT_LENGTH_SYNC = 24;
    private static final Correction INVALID_SYNC_DETECTION = new Correction(0d, Double.MAX_VALUE, 0f, 0f, 0f, 0f, 0);
    private static final Dibit[] SYNC_PATTERN_DIBITS = P25P1SyncDetector.syncPatternToDibits();
    private static final IntField NAC_FIELD = IntField.length12(0);
    private static final IntField DUID_FIELD = IntField.length4(12);

    private boolean mFineSync = false;
    private double mMaxFineSyncTimingAdjustment;
    private double mNoiseStandardDeviationThreshold;
    private double mObservedSamplesPerSymbol;
    private double mSamplePoint;

    //TODO: experiment - can we adjust the sample point at each symbol, while retaining the sync-optimized symbol timing value?
    private double mSamplePointAdjustment;
    private double mSamplePointAdjustmentMax;
    private double mSamplesPerSymbol;
    private float mLaggingSyncOffset1;
    private float mLaggingSyncOffset2;
    private float mOptimizeFineIncrement;
    private float[] mBuffer;
    private int mBufferPointer;
    private int mBufferReloadThreshold;
    private int mDebugSymbolCount;
    private int mSymbolsSinceLastSync = 0;
    private long mDebugSampleCount = 0;
    private long mDebugSymbolCountLastDetect = 0;
    private SyncResultsViewer mSyncResultsViewer;
    private final BCH_63_16_23_P25 mBCHDecoder = new BCH_63_16_23_P25();
    private final DibitDelayLine mSymbolDelayLine = new DibitDelayLine(DIBIT_LENGTH_SYNC);
    private final DibitToByteBufferAssembler mDibitAssembler = new DibitToByteBufferAssembler(300);
    private final Equalizer mEqualizer;
    private final FeedbackDecoder mFeedbackDecoder;
    private final NACTracker mNACTracker = new NACTracker();
    private final P25P1SoftMessageFramer mMessageFramer;
    private final P25P1SoftSyncDetector mSyncDetector = P25P1SoftSyncDetectorFactory.getDetector();
    private final P25P1SoftSyncDetector mSyncDetectorLag1 = P25P1SoftSyncDetectorFactory.getDetector();
    private final P25P1SoftSyncDetector mSyncDetectorLag2 = P25P1SoftSyncDetectorFactory.getDetector();

    /**
     * Constructs an instance
     * @param messageFramer to receive symbol decisions (dibits) and sync notifications.
     */
    public P25P1SoftSymbolProcessor(P25P1SoftMessageFramer messageFramer, Modulation modulation, FeedbackDecoder feedbackDecoder)
    {
        mMessageFramer = messageFramer;
        mEqualizer = (modulation == Modulation.C4FM ? new C4FMEqualizer() : new CQPSKEqualizer());
        mFeedbackDecoder = feedbackDecoder;
    }

    /**
     * Primary input method for receiving a stream of demodulated samples to process into symbols.
     * @param samples to process
     */
    public void receive(float[] samples)
    {
        int debugVisualizeAfterSample = 0;
        int samplesPointer = 0;
        float softSymbol, scorePrimary;
        Dibit delayedSymbol;
        Correction correctionCandidate;

        while(samplesPointer < samples.length)
        {
            //Note: buffer pointer can become greater than reload threshold during timing optimization at sync detect
            if(mBufferPointer >= mBufferReloadThreshold)
            {
                //Do reload
                int copyLength = Math.min(BUFFER_WORKSPACE_LENGTH, samples.length - samplesPointer);
                System.arraycopy(mBuffer, copyLength, mBuffer, 0, mBuffer.length - copyLength);
                System.arraycopy(samples, samplesPointer, mBuffer, mBuffer.length - copyLength, copyLength);
                samplesPointer += copyLength;
                mBufferPointer -= copyLength;
                mEqualizer.process(copyLength); //Equalize the newly added samples and optionally unwrap phases.
            }

            while(mBufferPointer < mBufferReloadThreshold)
            {
                mBufferPointer++;
                mSamplePoint--;
                mDebugSampleCount++;

                if(mSamplePoint < 1)
                {
                    mSymbolsSinceLastSync++;
                    mDebugSymbolCount++;
                    softSymbol = mEqualizer.getEqualizedSymbol(mBuffer[mBufferPointer], mBuffer[mBufferPointer + 1], mSamplePoint);

                    //TODO: comment this code out after we're finished with debug
                    getSyncResultsViewer().symbol(softSymbol);

                    //Broadcast the decoded soft symbol to an optionally registered listener (ie Symbol view in channel panel).
                    mFeedbackDecoder.broadcast(softSymbol);

                    Dibit symbol = toSymbol(softSymbol);

                    mEqualizer.adjust(softSymbol, symbol);
                    delayedSymbol = mSymbolDelayLine.insert(symbol);
                    mMessageFramer.receive(delayedSymbol);
                    mDibitAssembler.receive(delayedSymbol);

                    //TODO: debug
//                    if(mMessageFramer.isComplete())
//                    {
//                        System.out.println("\t\tSymbols: " + mDebugSymbolCount);
//                    }

                    String tag = "?";
                    scorePrimary = mSyncDetector.process(softSymbol);

                    //TODO: debug - why are we getting sync loss 720 bits on TSBK in LSM control channel sample
                    // with not a good sync score??
                    if(42578 <= mDebugSymbolCount && mDebugSymbolCount <= 42578)
                    {
                        mFineSync = false;
                        System.out.println(mDebugSymbolCount + " Score: " + scorePrimary + " Framer Complete:" + mMessageFramer.isComplete() + " Assembling:" + mMessageFramer.isAssembling());
                    }

                    correctionCandidate = INVALID_SYNC_DETECTION;

                    if(mFineSync)
                    {
                        if(mSymbolsSinceLastSync > 1 && scorePrimary > SYNC_THRESHOLD_DETECTION)
                        {
                            correctionCandidate = mEqualizer.optimize(0, scorePrimary);
                            tag = "FINE SYNC DETECTION - SCORE:" + scorePrimary;
                        }
                    }
                    else
                    {
                        //Check for lagging sync pattern
                        float lag1 = (float)(mBufferPointer + mSamplePoint - mLaggingSyncOffset1);
                        float lag2 = (float)(mBufferPointer + mSamplePoint - mLaggingSyncOffset2);
                        int lagIntegral1 = (int)Math.floor(lag1);
                        int lagIntegral2 = (int)Math.floor(lag2);
                        float softSymbolLag1 = mEqualizer.getEqualizedSymbol(mBuffer[lagIntegral1], mBuffer[lagIntegral1 + 1], lag1 - lagIntegral1);
                        float softSymbolLag2 = mEqualizer.getEqualizedSymbol(mBuffer[lagIntegral2], mBuffer[lagIntegral2 + 1], lag2 - lagIntegral2);
                        float scoreLag1 = mSyncDetectorLag1.process(softSymbolLag1);
                        float scoreLag2 = mSyncDetectorLag2.process(softSymbolLag2);

                        if(119798 <= mDebugSymbolCount && mDebugSymbolCount <= 119799)
                        {
                            System.out.println(mDebugSymbolCount + " Prim: " + scorePrimary + " Lag1: " + scoreLag1 + " Lag2: " + scoreLag2);
                        }

                        if(mSymbolsSinceLastSync > 1)
                        {
                            if(scorePrimary > SYNC_THRESHOLD_DETECTION && scorePrimary > scoreLag1 && scorePrimary > scoreLag2)
                            {
                                tag = "COARSE - [PRIMARY]:" + scorePrimary + " LAG1:" + scoreLag1 + " LAG2:" + scoreLag2;
                                correctionCandidate = mEqualizer.optimize(0.0f, scorePrimary);
                            }

                            if(correctionCandidate == INVALID_SYNC_DETECTION && scoreLag1 > SYNC_THRESHOLD_DETECTION && scoreLag1 > scoreLag2)
                            {
                                tag = "COARSE - PRIMARY:" + scorePrimary + " [LAG1]:" + scoreLag1 + " LAG2:" + scoreLag2;
                                correctionCandidate = mEqualizer.optimize(-mLaggingSyncOffset1, scoreLag1);
                            }

                            if(correctionCandidate == INVALID_SYNC_DETECTION && scoreLag2 > SYNC_THRESHOLD_DETECTION)
                            {
                                tag = "COARSE - PRIMARY:" + scorePrimary + " LAG1:" + scoreLag1 + " [LAG2]:" + scoreLag2;
                                correctionCandidate = mEqualizer.optimize(-mLaggingSyncOffset2, scoreLag2);
                            }
                        }
                    }

                    if(correctionCandidate.hasValidTiming())
                    {
                        validateNID(correctionCandidate);

                        //Detect when the correction candidate fails to validate the NID and we have a high-quality
                        //original sync detection score.  Attempt to validate the NID with no timing correction, using
                        //the original sync detection timing offset.
                        if(!correctionCandidate.isValid() && correctionCandidate.hasHighQualityDetectionScore())
                        {
                            //Remove the timing correction and use the detection score as both detection and optimization
                            //This limits the correct to just the equalizer update/adjustment.
                            correctionCandidate = mEqualizer.getCorrection(correctionCandidate.getAdditionalOffset(), 0.0, correctionCandidate.getDetectionScore(), correctionCandidate.getDetectionScore());
                            validateNID(correctionCandidate);
                        }

                        //Apply candidate correction values to timing and equalizer when we have a valid SYNC/NID
                        if(correctionCandidate.isValid())
                        {
                            apply(correctionCandidate);

                            //broadcast equalizer balance as the current frequency offset
                            long frequencyOffset = (long)(mEqualizer.balance() / HALF_PI * 1200.0f);
                            mFeedbackDecoder.broadcast(SourceEvent.frequencyErrorMeasurementSyncLocked(frequencyOffset, null));
                        }

//                        if(correctionCandidate.isValid() || correctionCandidate.hasHighQualityDetectionScore() ||
//                                (correctionCandidate.hasHighQualityOptimizationScore() && mMessageFramer.isComplete()))
                        if(correctionCandidate.isValid() || correctionCandidate.hasHighQualityDetectionScore())
                        {
                            mMessageFramer.syncDetected(correctionCandidate.getNAC(), correctionCandidate.getDataUnitID(), correctionCandidate.getCorrectedBitCount());
                            mFineSync = true;
                            mSymbolsSinceLastSync = 0;

                            //Overwrite the sync symbols in the symbol delay line
                            for(Dibit syncSymbol: SYNC_PATTERN_DIBITS)
                            {
                                mSymbolDelayLine.insert(syncSymbol);
                            }

                            System.out.println(correctionCandidate + " Samples [" + mDebugSampleCount + "] Symbols [" + mDebugSymbolCount + "]");

                            if(mDebugSampleCount > debugVisualizeAfterSample)
                            {
                                visualizeSyncDetect(0, true, "valid NID " + tag);
                            }
                        }
                        else if(correctionCandidate.hasHighQualityDetectionScore() && mMessageFramer.isComplete())
                        {
                            System.out.println("******************************************************");
                        }
                        else
                        {
//                            System.out.println(correctionCandidate + " Samples [" + mDebugSampleCount + "] Symbols [" + mDebugSymbolCount + "]");
//
//                            if(mDebugSampleCount > debugVisualizeAfterSample)
//                            {
//                                visualizeSyncDetect(0, true, "*** INVALID SYNC DETECTION *** " + tag + " OPTIMIZE SCORE:" + correctionCandidate.getOptimizationScore());
//                            }
                        }
                    }

                    if(mDebugSymbolCount > 300 && mDebugSymbolCount % 24 == 0)
                    {
                        visualizeSymbols();
                    }

                    mFineSync = mMessageFramer.isAssembling();

                    //Add another symbol's worth of samples to the counter
                    mSamplePoint += mObservedSamplesPerSymbol;
                }
            }
        }
    }

    /**
     * Applies the symbol timing and equalizer correction settings.
     * @param correction to apply
     */
    private void apply(Correction correction)
    {
        if(mFineSync)
        {
            double adjustment = correction.getTimingCorrection();
            adjustment = Math.max(adjustment, -mMaxFineSyncTimingAdjustment);
            adjustment = Math.min(adjustment, mMaxFineSyncTimingAdjustment);
            mSamplePoint += adjustment;
        }
        else
        {
            mSamplePoint += correction.getTimingCorrection();
        }

        //Reset the sample point intra-sync adjustment value.
        mSamplePointAdjustment = 0;

        mEqualizer.apply(correction);
    }

    private SyncResultsViewer getSyncResultsViewer()
    {
        if(mSyncResultsViewer == null)
        {
            mSyncResultsViewer = new SyncResultsViewer();
        }

        return mSyncResultsViewer;
    }

    /**
     * Debug method to visualize the contents of the sync detection for the samples and symbols and symbol timing.
     * @param score from the sync detector
     * @param primary sync detector (true) or secondary (false)
     */
    public void visualizeSyncDetect(float score, boolean primary, String tag)
    {
//        if(true)
//        {
//            return;
//        }

        int offset = 3;
        int length = (int)Math.ceil(mObservedSamplesPerSymbol * 23) + (2 * offset);
        int end = mBufferPointer + offset;
        int start = end - length;
        float[] symbols = new float[24];
        float[] samples = Arrays.copyOfRange(mBuffer, start, end);
        for(int i = 0; i < samples.length; i++)
        {
            samples[i] = mEqualizer.equalize(samples[i]);
        }

        double symbolPointer = mBufferPointer + mSamplePoint - (mObservedSamplesPerSymbol * 23);
        int symbolIntegral = (int)Math.floor(symbolPointer);
        double mu = symbolPointer - symbolIntegral;

        for(int x = 0; x < 24; x++)
        {
            symbols[x] = mEqualizer.getEqualizedSymbol(mBuffer[symbolIntegral], mBuffer[symbolIntegral + 1], mu);
            symbolPointer += mObservedSamplesPerSymbol;
            symbolIntegral = (int)Math.floor(symbolPointer);
            mu = symbolPointer - symbolIntegral;
        }

        float[] syncIntervals = new float[24];
        int adjust = mBufferPointer - length + offset;
        double pointer = mBufferPointer + mSamplePoint - adjust;

        for(int x = 23; x >= 0; x--)
        {
            syncIntervals[x] = (float)pointer;
            pointer -= mObservedSamplesPerSymbol;
        }

        CountDownLatch countDownLatch = new CountDownLatch(1);
        getSyncResultsViewer().receive(symbols, SYNC_PATTERN_SYMBOLS, samples, syncIntervals, mEqualizer.balance(), mEqualizer.gain(),
                "Score: " + score + (primary ? " PRIMARY " : " SECONDARY ") + (mFineSync ? "FINE " : "COARSE ") +
                        " EQ-B:" + mEqualizer.balance() + " EQ-G:" + mEqualizer.gain() + " " + tag, countDownLatch);

        try
        {
            countDownLatch.await();
        }
        catch(InterruptedException e)
        {
            throw new RuntimeException(e);
        }
    }

    /**
     * Debug method to visualize the symbol decisions
     */
    public void visualizeSymbols()
    {
        if(!mEqualizer.isInitialized())
        {
            return;
        }

        int offset = 3;
        int length = (int)Math.ceil(mObservedSamplesPerSymbol * 23) + (2 * offset);
        int end = mBufferPointer + offset;
        int start = end - length;
        float[] symbols = new float[24];
        float[] decisions = new float[24];
        float[] samples = Arrays.copyOfRange(mBuffer, start, end);
        for(int i = 0; i < samples.length; i++)
        {
            samples[i] = mEqualizer.equalize(samples[i]);
        }

        double symbolPointer = mBufferPointer + mSamplePoint - (mObservedSamplesPerSymbol * 23);
        int symbolIntegral = (int)Math.floor(symbolPointer);
        double mu = symbolPointer - symbolIntegral;

        for(int x = 0; x < 24; x++)
        {
            symbols[x] = mEqualizer.getEqualizedSymbol(mBuffer[symbolIntegral], mBuffer[symbolIntegral + 1], mu);
            decisions[x] = toSymbol(symbols[x]).getIdealPhase();
            symbolPointer += mObservedSamplesPerSymbol;
            symbolIntegral = (int)Math.floor(symbolPointer);
            mu = symbolPointer - symbolIntegral;
        }

        float[] syncIntervals = new float[24];
        int adjust = mBufferPointer - length + offset;
        double pointer = mBufferPointer + mSamplePoint - adjust;

        for(int x = 23; x >= 0; x--)
        {
            syncIntervals[x] = (float)pointer;
            pointer -= mObservedSamplesPerSymbol;
        }

        CountDownLatch countDownLatch = new CountDownLatch(1);
        getSyncResultsViewer().receive(symbols, decisions, samples, syncIntervals, mEqualizer.balance(), mEqualizer.gain(),
                "Symbol Decisions", countDownLatch);

        try
        {
            countDownLatch.await();
        }
        catch(InterruptedException e)
        {
            throw new RuntimeException(e);
        }
    }

    /**
     * Registers the listener to receive demodulated bit stream buffers.
     * @param listener to register
     */
    public void setBufferListener(Listener<ByteBuffer> listener)
    {
        mDibitAssembler.setBufferListener(listener);
    }

    /**
     * Indicates if there is a registered buffer listener
     */
    public boolean hasBufferListener()
    {
        return mDibitAssembler.hasBufferListeners();
    }

    /**
     * Sets or updates the samples per symbol
     * @param samplesPerSymbol to apply.
     */
    public void setSamplesPerSymbol(float samplesPerSymbol)
    {
        mSamplesPerSymbol = samplesPerSymbol;
        mOptimizeFineIncrement = samplesPerSymbol * .004f; //Adjust at .4%
        mObservedSamplesPerSymbol = samplesPerSymbol;
        mMaxFineSyncTimingAdjustment = samplesPerSymbol * .2; // 1/5th of a symbol period
        mNoiseStandardDeviationThreshold = Dibit.D01_PLUS_3.getIdealPhase() * 2 / mSamplesPerSymbol * 1.2; //120% of optimal
        mSamplePoint = samplesPerSymbol;
        mSamplePointAdjustmentMax = samplesPerSymbol / 2;
        mLaggingSyncOffset1 = samplesPerSymbol / 3;
        mLaggingSyncOffset2 = mLaggingSyncOffset1 * 2;
        int bufferLength = BUFFER_WORKSPACE_LENGTH + (int)(Math.ceil((DIBIT_LENGTH_SYNC + DIBIT_LENGTH_NID + 2) * samplesPerSymbol));
        mBuffer = new float[bufferLength];
        mBufferReloadThreshold = mBuffer.length - (int)Math.ceil(samplesPerSymbol * (DIBIT_LENGTH_NID + 1));
        mBufferPointer = mBufferReloadThreshold;
    }

    /**
     * Resamples the NID dibits using the supplied adjustment.  If the NID dibits pass error correction, notifies the
     * message framer with the extracted NAC and DUID values and overwrites the NID dibit delay buffer with the
     * static sync symbols and the resampled NID dibits so that the message framer and dibit assembler receive the
     * optimally sampled sync and NID dibit sequences.
     * @param correction (timing) to apply when resampling the NID.
     * @return true if a valid NID sequence was sampled to indicate that the correction value should be permanent
     */
    private Correction validateNID(Correction correction)
    {
        //Current sample point + adjustment is pointing to the final sync symbol.  Resample the NID from here.
        double pointer = mBufferPointer + mSamplePoint + correction.getTimingCorrection() + mObservedSamplesPerSymbol;
        double fractional;
        int integral;
        float softSymbol = 0;
        Dibit symbol;

        //Capture just the 63-bit BCH protected NID codeword including the 64th parity bit which we ignore.
        CorrectedBinaryMessage candidateNID = new CorrectedBinaryMessage(64);
        Dibit[] resampledNIDSymbols = new Dibit[33];

        for(int x = 0; x < DIBIT_LENGTH_NID; x++)
        {
            integral = (int) Math.floor(pointer);
            fractional = pointer - integral;
            softSymbol = mEqualizer.getEqualizedSymbol(mBuffer[integral], mBuffer[integral + 1], fractional, correction);
            symbol = toSymbol(softSymbol);
            resampledNIDSymbols[x] = symbol;

            //Skip the status symbol at dibit 11
            if(x != 11)
            {
                candidateNID.add(symbol.getBit1(), symbol.getBit2());
            }

            pointer += mObservedSamplesPerSymbol;
        }

        int trackedNAC = mNACTracker.getTrackedNAC();
        mBCHDecoder.decode(candidateNID, trackedNAC);

        //If error correction fails, return the original correction candidate
        if(candidateNID.getCorrectedBitCount() < 0)
        {
            correction.addCorrectedBitCount(candidateNID.getCorrectedBitCount());
            return correction;
        }

        int nac = candidateNID.getInt(NAC_FIELD);
        P25P1DataUnitID duid = P25P1DataUnitID.fromValue(candidateNID.getInt(DUID_FIELD));

        //The BCH decoder can over-correct the NID and produce an invalid NAC.  Compare it against the tracked NID to
        //flag it as invalid NID when this happens.  The NAC tracker will give us a value of 0 until it has enough
        //observations of a valid NID value.
        mNACTracker.track(nac);

        if(trackedNAC > 0 && trackedNAC != nac)
        {
            return correction;
        }

        correction.setNID(nac, duid);
        correction.addCorrectedBitCount(candidateNID.getCorrectedBitCount());
        return correction;
    }

    private static void log(CorrectedBinaryMessage a, P25P1DataUnitID duid, int nac, boolean corrected)
    {
        StringBuilder sb = new StringBuilder();
        sb.append("\tNID: ").append(a);
        sb.append(" NAC:").append(nac);
        sb.append(" DUID:").append(duid);
        sb.append(" CORRECTED:").append(corrected);

        if(corrected)
        {
            sb.append(" BITS:").append(a.getCorrectedBitCount());
        }
        else
        {
            sb.append("\t\t** ERROR **");
        }

        System.out.println(sb);
    }

    /**
     * Decodes the sample value to determine the correct QPSK quadrant and maps the value to a Dibit symbol.
     * @param sample in radians.
     * @return symbol decision.
     */
    private static Dibit toSymbol(float sample)
    {
        if(sample > 0)
        {
            return sample > SOFT_SYMBOL_QUADRANT_BOUNDARY ? Dibit.D01_PLUS_3 : Dibit.D00_PLUS_1;
        }
        else
        {
            return sample < -SOFT_SYMBOL_QUADRANT_BOUNDARY ? Dibit.D11_MINUS_3 : Dibit.D10_MINUS_1;
        }
    }

    /**
     * Symbol timing and equalizer correction candidate settings
     */
    public static class Correction
    {
        private final DecimalFormat DECIMAL_FORMAT = new DecimalFormat("+0.00000;-0.00000");
        private double mAdditionalOffset;
        private double mTimingAdjustment;
        private float mBalanceAdjustment;
        private float mGainAdjustment;
        private float mDetectionScore;
        private float mOptimizationScore;
        private int mNAC;
        private P25P1DataUnitID mDataUnitID = P25P1DataUnitID.PLACE_HOLDER;
        private int mCorrectedBitCount = 0;

        /**
         * Constructs an instance
         * @param timingAdjustment correction for symbol sampling
         * @param balanceAdjustment correction for equalizer
         * @param gainAdjustment correction for equalizer
         * @param bitErrorCount in the detected sync pattern
         */
        public Correction(double additionalOffset, double timingAdjustment, float balanceAdjustment, float gainAdjustment,
                          float detectionScore, float optimizationScore, int bitErrorCount)
        {
            mAdditionalOffset = additionalOffset;
            mTimingAdjustment = timingAdjustment;
            mBalanceAdjustment = balanceAdjustment;
            mGainAdjustment = gainAdjustment;
            mDetectionScore = detectionScore;
            mOptimizationScore = optimizationScore;
            mCorrectedBitCount = bitErrorCount;
        }

        /**
         * Resets the timing adjustment to zero so that the correction can be used to reevaluate the NID using no
         * timing adjustment.  This is used for cases where the original sync detection score is high quality and the
         * optimization adjustment candidate produces a failed NID validation and a low optimization score.
         */
        public void removeTimingAdjustment()
        {
            mTimingAdjustment = 0;
        }

        @Override
        public String toString()
        {
            StringBuilder sb = new StringBuilder();

            if(hasValidTiming())
            {
                if(isValid())
                {
                    sb.append("\tCORRECTION - NAC [").append(mNAC);
                    sb.append("] DUID [").append(mDataUnitID.toString());
                    sb.append("] Bit Errors [").append(mCorrectedBitCount).append("]");
                }
                else
                {
                    sb.append("CORRECTION - INVALID NID");
                }

                sb.append(" Offset [").append(mAdditionalOffset);
                sb.append("] Timing Adjust [").append(DECIMAL_FORMAT.format(mTimingAdjustment));
                sb.append("] Detection Score [").append(mDetectionScore);
                sb.append("] Optimization Score [").append(mOptimizationScore);
                sb.append("] Eq Balance [").append(DECIMAL_FORMAT.format(mBalanceAdjustment));
                sb.append("] Eq Gain [").append(DECIMAL_FORMAT.format(mGainAdjustment));
                sb.append("]");
            }
            else
            {
                sb.append("Correction - INVALID TIMING");
            }
            return sb.toString();
        }

        /**
         * Candidate timing correction
         * @return correction
         */
        public double getTimingCorrection()
        {
            return mAdditionalOffset + mTimingAdjustment;
        }

        /**
         * Additional offset adjustment based on the location of the triggering sync detector.  The primary sync
         * detector has no additional offset, but a lagging sync detector has a lagging offset.
         * @return addtional offset from lagging sync detector.
         */
        public double getAdditionalOffset()
        {
            return mAdditionalOffset;
        }

        /**
         * Original sync detection score.
         * @return score
         */
        public float getDetectionScore()
        {
            return mDetectionScore;
        }

        /**
         * Timing optimization score.
         * @return score
         */
        public float getOptimizationScore()
        {
            return mOptimizationScore;
        }

        /**
         * Equalizer balance correction value.
         * @return correction
         */
        public float getBalanceAdjustment()
        {
            return mBalanceAdjustment;
        }

        /**
         * Equalizer gain correction value
         * @return correction.
         */
        public float getGainAdjustment()
        {
            return mGainAdjustment;
        }

        /**
         * Sets the detected data unit ID.
         * @param dataUnitID that was detected.
         */
        public void setNID(int nac, P25P1DataUnitID dataUnitID)
        {
            mNAC = nac;
            mDataUnitID = dataUnitID;
        }

        /**
         * Adds to the bit error count with the number of bit errors corrected in the NID by the BCH decoder
         * @param correctedBitCount for the corrected NID
         */
        public void addCorrectedBitCount(int correctedBitCount)
        {
            mCorrectedBitCount += correctedBitCount;
        }

        /**
         * Number of bits that were corrected across the SYNC and NID
         * @return corrected bit count.
         */
        public int getCorrectedBitCount()
        {
            return mCorrectedBitCount;
        }

        /**
         * Detected data unit ID
         * @return data unit ID
         */
        public P25P1DataUnitID getDataUnitID()
        {
            return mDataUnitID;
        }

        public int getNAC()
        {
            return mNAC;
        }

        /**
         * Indicates if this correction has valid timing adjustment information.
         * @return true if the timing correction is not the default (ie no timing) double max value.
         */
        public boolean hasValidTiming()
        {
            return getTimingCorrection() != Double.MAX_VALUE;
        }

        /**
         * Indicates if this correction has a valid NID or the optimization (or detection) score is high quality.
         * @return true if valid.
         */
        public boolean isValid()
        {
            return mDataUnitID != P25P1DataUnitID.PLACE_HOLDER && getOptimizationScore() > SYNC_THRESHOLD_EQUALIZED;
        }

        /**
         * Indicates if the original sync detection score was high quality and is a higher score thant the
         * optimization score.  This indicates a failed optimization that can be reevaluated for NID detection using
         * no timing adjustment.
         * @return true if the detection score is high quality.
         */
        public boolean hasHighQualityDetectionScore()
        {
            return getDetectionScore() > SYNC_THRESHOLD_EQUALIZED;
        }

        /**
         * Indicates if the optimization score is high quality, higher than the equalization threshold.
         * @return true if high quality
         */
        public boolean hasHighQualityOptimizationScore()
        {
            return getOptimizationScore() >= getDetectionScore() && getOptimizationScore() > SYNC_THRESHOLD_EQUALIZED;
        }
    }

    /**
     * Base equalizer class
     */
    abstract class Equalizer
    {
        protected static final float BALANCE_LOOP_GAIN = 0.3f;
        protected static final float BALANCE_MAX_ADJUSTMENT = (float)(Math.PI / 6.0);
        protected boolean mInitialized = false;
        protected float mBalance = 0.0f;
        protected float mOptimizedBalance = 0.0f;
        protected float mBalanceAdjustment = 0.0f;
        protected float mGain = 1.0f;

        /**
         * On sync detection, calculate the optimal timing adjustment that achieves the highest sync correlation score or
         * return an INVALID_SYNC_DETECTION sentinel value if the correlation score doesn't exceed the threshold.
         *
         * @param additionalOffset from current mBufferPointer and mSamplePoint.  This can be zero offset for the primary
         * sync detector or a lagging offset for the lagging sync detectors.
         * @param detectionScore from the sync detector, used to evaluate the score from the optimized timing
         * adjustment - if the optimized score is lower than the detection score, don't do the timing adjustment.
         * @return correction with timing adjustment or NO_OPTIMIZATION sentinel value.
         */
        public abstract Correction optimize(double additionalOffset, float detectionScore);

        /**
         * Equalize the symbol with balance and optional gain.
         *
         * @param symbol to equalize.
         */
        public abstract float equalize(float symbol);

        public abstract void adjust(float softSymbol, Dibit symbolDecision);

        /**
         * Equalizes both samples with optional phase wrap detection and returns the interpolated value at the mu offset.
         *
         * @param sample1 of the sample stream
         * @param sample2 of the sample stream
         * @param mu interpolation point between sample 1 and sample 2
         * @return equalized symbol
         */
        public float getEqualizedSymbol(float sample1, float sample2, double mu)
        {
            sample1 = equalize(sample1);
            sample2 = equalize(sample2);
            return LinearInterpolator.calculate(sample1, sample2, mu);
        }

        public float getEqualizedSymbol(float sample1, float sample2, double mu, Correction correction)
        {
            sample1 = (sample1 + mEqualizer.balance() + correction.getBalanceAdjustment());// * correction.getGain();
            sample2 = (sample2 + mEqualizer.balance() + correction.getBalanceAdjustment());// * correction.getGain();

            if(sample1 > Math.PI)
            {
                sample1 -= TWO_PI;
            }
            else if(sample1 < -Math.PI)
            {
                sample1 += TWO_PI;
            }

            if(sample2 > Math.PI)
            {
                sample2 -= TWO_PI;
            }
            else if(sample2 < -Math.PI)
            {
                sample2 += TWO_PI;
            }

            return LinearInterpolator.calculate(sample1, sample2, mu);
        }

        /**
         * Process the samples buffer to correct the balance and gain of the (copyLength) newest samples in the buffer.
         *
         * @param copyLength quantity of newly added samples in the buffer
         */
        public abstract void process(int copyLength);

        /**
         * Process the samples buffer to detect if the deviation between symbols exceeds a threshold.
         *
         * @param offset into the sample buffer to the last symbol.
         * @return true if noisy
         */
        public abstract boolean isNoisy(double offset);

        /**
         * Calculates the sync correlation score at the specified offset and samples per symbol interval.
         *
         * @param offset to the final symbol in the soft symbol buffer
         * @param samplesPerSymbol spacing to test for.
         * @return correlation score.
         */
        public abstract float score(double offset, double samplesPerSymbol);

        /**
         * Indicates if this equalizer is initialized, meaning it has processed at least 1x sync detection to establish
         * initial gain and balance values.
         *
         * @return true if initialized.
         */
        public boolean isInitialized()
        {
            return mInitialized;
        }

        /**
         * Current balance value
         *
         * @return balance value.
         */
        public float balance()
        {
            return mBalance;
        }

        /**
         * Current gain value.
         *
         * @return gain value
         */
        public float gain()
        {
            return mGain;
        }

        /**
         * Applies equalizer correction settings.
         *
         * @param correction settings to apply
         */
        public void apply(Correction correction)
        {
            //Re-initialize the equalizer any time the balance correction value exceeds the threshold.
            if(mInitialized && Math.abs(correction.getBalanceAdjustment()) > EQUALIZER_RECALIBRATE_THRESHOLD)
            {
                System.out.println("Equalizer - Excessive Balance Detected - Balance: " + DF.format(correction.getBalanceAdjustment()) + " Gain: " + DF.format(correction.getGainAdjustment()));
                mInitialized = false;
            }

            //Limit equalizer adjustments using a control loop at each sync detect after the initial equalizer setup or
            //apply as new settings on initial sync detect or any time an excess balance correction is supplied.
            if(mInitialized)
            {
                mBalance += (correction.getBalanceAdjustment() * EQUALIZER_LOOP_GAIN);
                mGain += (correction.getGainAdjustment() * EQUALIZER_LOOP_GAIN);
            }
            else
            {
                mBalance += correction.getBalanceAdjustment();
                mGain += correction.getGainAdjustment();
            }

            if(mBalance > Math.PI)
            {
                mBalance -= TWO_PI;
            }
            else if(mBalance < -Math.PI)
            {
                mBalance += TWO_PI;
            }

            mOptimizedBalance = mBalance;
            mBalanceAdjustment = 0f;

            //Constrain gain between 1.0f and 1.35f
            mGain = Math.min(mGain, EQUALIZER_MAXIMUM_GAIN);
            mGain = Math.max(mGain, 1.0f);
            mInitialized = true;
        }

        /**
         * Calculates a correction update for the equalizer balance and gain when the sync pattern is detected in the
         * sample buffer, using the supplied timing correction argument.  Resamples the sync symbols and compares each
         * soft symbol to the ideal symbol phase to develop average error measurements for balance and gain.  On initial
         * sync detection, the equalizer settings are applied to the samples in the buffer allowing the symbols to be
         * resampled during coarse sync acquisition.
         *
         * @param additionalOffset either 0.0 for the primary sync detector or the offset to the lagging sync detector
         * @param timingCorrection to apply
         * @param detectionScore from the sync detector
         * @param optimizationScore as calculated for the timing correction/adjustment
         * @return correction candidate
         */
        public abstract Correction getCorrection(double additionalOffset, double timingCorrection, float detectionScore, float optimizationScore);
    }

    /**
     * C4FM equalizer implementation
     */
    class C4FMEqualizer extends Equalizer
    {
        /**
         * Equalize the symbol by applying balance and multiplying with gain value.
         * @param symbol to equalize.
         * @return equalized symbol
         */
        @Override
        public float equalize(float symbol)
        {
            return (symbol + mBalance) * mGain;
        }

        /**
         * Adjusts the symbol balance from the symbol error to address multi-path and fading between sync periods.
         */
        public void adjust(float softSymbol, Dibit symbol)
        {
            double adjustment = 0;

            if(softSymbol < symbol.getIdealPhase())
            {
                if(mBuffer[mBufferPointer] > mBuffer[mBufferPointer + 1])
                {
                    adjustment = -SYMBOL_TIMING_ADJUSTMENT;
                }
                else
                {
                    adjustment = SYMBOL_TIMING_ADJUSTMENT;
                }
            }
            else
            {
                if(mBuffer[mBufferPointer] > mBuffer[mBufferPointer + 1])
                {
                    adjustment = SYMBOL_TIMING_ADJUSTMENT;
                }
                else
                {
                    adjustment = -SYMBOL_TIMING_ADJUSTMENT;
                }
            }

            if(Math.abs(mSamplePointAdjustment + adjustment) <= mSamplePointAdjustmentMax)
            {
//                System.out.println("Timing Adjustment [" + DF2.format(mSamplePointAdjustment) + "] Adjusted: " + DF2.format(adjustment));
                mSamplePointAdjustment += adjustment;
                mSamplePoint += adjustment;
            }

            //            if(mInitialized)
//            {
//                mBalanceAdjustment += (symbol.getIdealPhase() - softSymbol) * BALANCE_LOOP_GAIN;
//                mBalanceAdjustment = Math.max(mBalanceAdjustment, -BALANCE_MAX_ADJUSTMENT);
//                mBalanceAdjustment = Math.min(mBalanceAdjustment, BALANCE_MAX_ADJUSTMENT);
//                mBalance = mOptimizedBalance + mBalanceAdjustment;
//            }
        }

        /**
         * On sync detection, calculates the optimal timing adjustment that achieves the highest sync correlation score or
         * returns an INVALID_SYNC_DETECTION sentinel value if the correlation score doesn't exceed the threshold.
         * @param additionalOffset from current mBufferPointer and mSamplePoint.  This can be zero offset for the primary
         * sync detector or a lagging offset for the lagging sync detectors.
         * @return optimized timing adjustment or NO_OPTIMIZATION sentinel value.
         */
        public Correction optimize(double additionalOffset, float detectionScore)
        {
            //Offset is the start of the first sample of the first symbol of the sync pattern calculated from the current
            //buffer pointer and sample point which should be the final sample of the final symbol of the detected sync.
            double offset = mBufferPointer + mSamplePoint + additionalOffset;

            //Reject any sync detections where the sample:sample standard deviation exceeds the noise threshold.
            if(mEqualizer.isNoisy(offset))
            {
                return INVALID_SYNC_DETECTION;
            }

            //Find the optimal symbol timing
            double stepSize = mSamplesPerSymbol / (mFineSync ? 16.0 : 8.0); //Start at 1/8th for coarse & 1/16th for fine
            double stepSizeMin = mOptimizeFineIncrement;
            double adjustment = 0.0;

            //In coarse sync mode, constrain max adjustment to half a symbol period so that a lagging sync detect doesn't
            //preempt a primary sync detect prematurely and cause a significant timing correction.  So, we constrain the
            //max correction to a half symbol period for coarse sync mode.
            double adjustmentMax = mFineSync ? mSamplesPerSymbol : (mSamplesPerSymbol / 2.0);
            double candidate = offset;

            float scoreCenter = mEqualizer.score(candidate, mObservedSamplesPerSymbol);

            candidate = offset - stepSize;
            float scoreLeft = mEqualizer.score(candidate, mObservedSamplesPerSymbol);

            candidate = offset + stepSize;
            float scoreRight = mEqualizer.score(candidate, mObservedSamplesPerSymbol);

            while(stepSize > stepSizeMin && Math.abs(adjustment) <= adjustmentMax)
            {
                if(scoreLeft > scoreRight && scoreLeft > scoreCenter)
                {
                    adjustment -= stepSize;
                    scoreRight = scoreCenter;
                    scoreCenter = scoreLeft;

                    candidate = offset + adjustment - stepSize;
                    scoreLeft = mEqualizer.score(candidate, mObservedSamplesPerSymbol);
                }
                else if(scoreRight > scoreLeft && scoreRight > scoreCenter)
                {
                    adjustment += stepSize;
                    scoreLeft = scoreCenter;
                    scoreCenter = scoreRight;

                    candidate = offset + adjustment + stepSize;
                    scoreRight = mEqualizer.score(candidate, mObservedSamplesPerSymbol);
                }
                else
                {
                    stepSize *= 0.5f;

                    if(stepSize > stepSizeMin)
                    {
                        candidate = offset + adjustment - stepSize;
                        scoreLeft = mEqualizer.score(candidate, mObservedSamplesPerSymbol);

                        candidate = offset + adjustment + stepSize;
                        scoreRight = mEqualizer.score(candidate, mObservedSamplesPerSymbol);
                    }
                }
            }

            //If we didn't find an optimal correlation score above the 95 threshold, return a false sync.
            if(scoreCenter < SYNC_THRESHOLD_OPTIMIZED)
            {
                return INVALID_SYNC_DETECTION;
            }

            //        System.out.println("\t\t$$$ Adjustment: " + adjustment + " Additional: " + additionalOffset + " Total: " + (adjustment + additionalOffset));

            return mEqualizer.getCorrection(additionalOffset, adjustment, detectionScore, scoreCenter);
        }

        /**
         * Calculates a correction update for the equalizer balance and gain when the sync pattern is detected in the
         * sample buffer, using the supplied timing correction argument.  Resamples the sync symbols and compares each
         * soft symbol to the ideal symbol phase to develop average error measurements for balance and gain.  On initial
         * sync detection, the equalizer settings are applied to the samples in the buffer allowing the symbols to be
         * resampled during coarse sync acquisition.
         */
        public Correction getCorrection(double additionalOffset, double timingCorrection, float detectionScore, float optimizationScore)
        {
            double resampleStart = mBufferPointer + mSamplePoint + timingCorrection;
            int resampleStartIntegral = (int)Math.floor(resampleStart);
            float symbol = SYNC_PATTERN_SYMBOLS[23];
            float resampledSoftSymbol = LinearInterpolator.calculate(mBuffer[resampleStartIntegral],
                    mBuffer[resampleStartIntegral + 1], resampleStart - resampleStartIntegral);
            resampledSoftSymbol = (resampledSoftSymbol + mEqualizer.mBalance) * mEqualizer.mGain;

            //unwrap phase
            if(resampledSoftSymbol > Math.PI)
            {
                resampledSoftSymbol -= TWO_PI;
            }
            else if(resampledSoftSymbol < -Math.PI)
            {
                resampledSoftSymbol += TWO_PI;
            }
            float balancePlus3Symbols = 0;
            float balanceMinus3Symbols = resampledSoftSymbol - symbol;
            float gainAccumulator = Math.abs(symbol) - Math.abs(resampledSoftSymbol);
            Dibit resampledDibit = toSymbol(resampledSoftSymbol);
            int bitErrorCount = SYNC_PATTERN_DIBITS[23].getBitErrorFrom(resampledDibit);

            resampleStart -= (23 * mObservedSamplesPerSymbol);
            resampleStartIntegral = (int)Math.floor(resampleStart);

            for(int x = 0; x < 23; x++)
            {
                if(resampleStartIntegral >= 0)
                {
                    symbol = SYNC_PATTERN_SYMBOLS[x];
                    resampledSoftSymbol = LinearInterpolator.calculate(mBuffer[resampleStartIntegral],
                            mBuffer[resampleStartIntegral + 1], resampleStart - resampleStartIntegral);
                    resampledSoftSymbol = (resampledSoftSymbol + mEqualizer.mBalance) * mEqualizer.mGain;

                    //unwrap phase
                    if(resampledSoftSymbol > Math.PI)
                    {
                        resampledSoftSymbol -= TWO_PI;
                    }
                    else if(resampledSoftSymbol < -Math.PI)
                    {
                        resampledSoftSymbol += TWO_PI;
                    }

                    resampledDibit = toSymbol(resampledSoftSymbol);
                    bitErrorCount += SYNC_PATTERN_DIBITS[x].getBitErrorFrom(resampledDibit);

                    if(symbol > 0)
                    {
                        balancePlus3Symbols += (resampledSoftSymbol - symbol);
                    }
                    else
                    {
                        balanceMinus3Symbols += (resampledSoftSymbol - symbol);
                    }

                    gainAccumulator += Math.abs(symbol) - Math.abs(resampledSoftSymbol);
                }

                resampleStart += mObservedSamplesPerSymbol;
                resampleStartIntegral = (int)Math.floor(resampleStart);
            }

            balancePlus3Symbols /= -11.0f; //There are 11x Plus 3 and 13x Minus 3 symbols in the sync pattern.
            balanceMinus3Symbols /= -13.0f;
            float balanceAverage = (balancePlus3Symbols + balanceMinus3Symbols) / 2f;
            //            System.out.println("Balance [" + balanceAverage + "] Plus3 [" + balancePlus3Symbols + "] Minus3 [" + balanceMinus3Symbols + "]");
            gainAccumulator /= (24.0f * Dibit.D01_PLUS_3.getIdealPhase());

            return new Correction(additionalOffset, timingCorrection, balanceAverage, gainAccumulator, detectionScore,
                    optimizationScore, bitErrorCount);
        }

        /**
         * Indicates if the samples in the sample buffer that contain a detected sync pattern have a standard deviation
         * that is lower than the expected sample to sample deviation for a modulated signal.  False detects against
         * noise tend to have a standard deviation that is 2x the expected value.
         * @param offset to the sample representing the final symbol in the detected sync pattern.
         * @return true if the standard deviation is more than expected.
         */
        public boolean isNoisy(double offset)
        {
            StandardDeviation standardDeviation = new StandardDeviation();
            int start = (int)Math.floor(offset - (23 * mObservedSamplesPerSymbol));
            int end = (int)Math.ceil(offset);
            end = Math.min(end, mBuffer.length - 1);

            for(int i = start; i < end; i++)
            {
                standardDeviation.increment(mBuffer[i] - mBuffer[i + 1]);
            }

            return standardDeviation.getResult() > mNoiseStandardDeviationThreshold;
        }

        @Override
        public void process(int copyLength)
        {
            for(int x = mBuffer.length - copyLength; x < mBuffer.length; x++)
            {
                //Unwrap phases
                if(mBuffer[x - 1] > 1.5f && mBuffer[x] < -1.5f)
                {
                    mBuffer[x] += TWO_PI;
                }
                else if(mBuffer[x - 1] < -1.5f && mBuffer[x] > 1.5f)
                {
                    mBuffer[x] -= TWO_PI;
                }
            }
        }

        /**
         * Calculates the sync correlation score at the specified offset and samples per symbol interval.
         * @param offset to the final symbol in the soft symbol buffer
         * @param samplesPerSymbol spacing to test for.
         * @return correlation score.
         */
        public float score(double offset, double samplesPerSymbol)
        {
            int maxPointer = mBuffer.length - 1;
            float softSymbol;

            double pointer = offset - (samplesPerSymbol * 23.0);
            int bufferPointer = (int)Math.floor(pointer);
            double fractional = pointer - bufferPointer;

            float score = 0;

            for(int x = 0; x < 24; x++)
            {
                if(bufferPointer < maxPointer)
                {
                    softSymbol = LinearInterpolator.calculate(mBuffer[bufferPointer], mBuffer[bufferPointer + 1], fractional);
                    softSymbol = (softSymbol + mEqualizer.mBalance) * mEqualizer.mGain;
                }
                else
                {
                    softSymbol = 0.0f;
                }

                score += softSymbol * SYNC_PATTERN_SYMBOLS[x];
                pointer += samplesPerSymbol;
                bufferPointer = (int)Math.floor(pointer);
                fractional = pointer - bufferPointer;
            }

            return score;
        }
    }

    /**
     * CQPSK (LSM) equalizer implementation
     */
    class CQPSKEqualizer extends Equalizer
    {
        /**
         * Adjusts the symbol balance from the symbol error to address multi-path and fading between sync periods.
         */
        public void adjust(float softSymbol, Dibit symbol)
        {
            double adjustment = 0;

            if(softSymbol < symbol.getIdealPhase())
            {
                if(mBuffer[mBufferPointer] > mBuffer[mBufferPointer + 1])
                {
                    adjustment = -SYMBOL_TIMING_ADJUSTMENT;
                }
                else
                {
                    adjustment = SYMBOL_TIMING_ADJUSTMENT;
                }
            }
            else
            {
                if(mBuffer[mBufferPointer] > mBuffer[mBufferPointer + 1])
                {
                    adjustment = SYMBOL_TIMING_ADJUSTMENT;
                }
                else
                {
                    adjustment = -SYMBOL_TIMING_ADJUSTMENT;
                }
            }

            if(Math.abs(mSamplePointAdjustment + adjustment) <= mSamplePointAdjustmentMax)
            {
//                System.out.println("Timing Adjustment [" + DF2.format(mSamplePointAdjustment) + "] Adjusted: " + DF2.format(adjustment));
                mSamplePointAdjustment += adjustment;
                mSamplePoint += adjustment;
            }

            if(isInitialized())
            {
                mBalanceAdjustment += (symbol.getIdealPhase() - softSymbol) * BALANCE_LOOP_GAIN;
                mBalanceAdjustment = Math.max(mBalanceAdjustment, -BALANCE_MAX_ADJUSTMENT);
                mBalanceAdjustment = Math.min(mBalanceAdjustment, BALANCE_MAX_ADJUSTMENT);
                mBalance = mOptimizedBalance + mBalanceAdjustment;
            }
        }


        public Correction optimize(double additionalOffset, float detectionScore)
        {
            if(mDebugSymbolCount == 5297)
            {
                int a = 0;
            }
            float halfSPS = (float)(mObservedSamplesPerSymbol / 2.0f);
            double endOffset = (mBufferPointer + mSamplePoint + additionalOffset); //Any additional offset is negative
            double startOffset = endOffset - (mObservedSamplesPerSymbol * 23);

            int start = (int)Math.floor(startOffset - mObservedSamplesPerSymbol);
            int end = (int)Math.ceil(endOffset + mObservedSamplesPerSymbol) + 2;
            float startDelta = (float)(startOffset - start) - 0.5f;
            float adjustment = 0.0f;
            float maxAdjustment = mEqualizer.isInitialized() ? (halfSPS / 6) : halfSPS;

            float[] derivatives = new float[end - start];
            int derivativesPointer = 0;
            float sample1 = mEqualizer.equalize(mBuffer[start]);
            float sample2 = mEqualizer.equalize(mBuffer[start + 1]);

            for(int x = start + 2; x < end; x++)
            {
                float derivative = Math.abs(sample1 - sample2);

                if(derivative < 6.0f)
                {
                    derivatives[derivativesPointer++] = derivative;
                }

                sample1 = sample2;
                sample2 = mEqualizer.equalize(mBuffer[x]);
            }

            float increment = 1.0f;
            float center = startDelta;
            float left = center - increment;
            float right = center + increment;

            float leftScore = score(derivatives, left, halfSPS);
            float centerScore = score(derivatives, center, halfSPS);
            float rightScore = score(derivatives, right, halfSPS);

            while(increment > 0.02f && Math.abs(adjustment) <= maxAdjustment)
            {
                if(leftScore > centerScore && leftScore > rightScore)
                {
                    right = center;
                    rightScore = centerScore;
                    center = left;
                    centerScore = leftScore;
                    left = center - increment;
                    leftScore = score(derivatives, left, halfSPS);
                    adjustment -= increment;
                }
                else if(rightScore > leftScore && rightScore > centerScore)
                {
                    left = center;
                    leftScore = centerScore;
                    center = right;
                    centerScore = rightScore;
                    right = center + increment;
                    rightScore = score(derivatives, right, halfSPS);
                    adjustment += increment;
                }
                else
                {
                    increment /= 2.0f;
                    left = center - increment;
                    leftScore = score(derivatives, left, halfSPS);
                    right = center + increment;
                    rightScore = score(derivatives, right, halfSPS);
                }
            }

            //Final check to see if left or right score is better than center.
            if(leftScore > centerScore)
            {
                adjustment -= increment;
            }
            else if(rightScore > centerScore)
            {
                adjustment += increment;
            }

            adjustment += 0.5f; //Adjust by 1/2 sample to account for samples-to-derivatives conversion.

            float score = mEqualizer.score(mBufferPointer + mSamplePoint + adjustment + additionalOffset, mObservedSamplesPerSymbol);
            return mEqualizer.getCorrection(additionalOffset, adjustment, detectionScore, score);
        }

        /**
         * LSM derivatives scoring method.
         * @param derivatives
         * @param offset
         * @param halfSPS
         * @return
         */
        private static float score(float[] derivatives, float offset, float halfSPS)
        {
            float score = 0f;

            //TODO: optimize the variable allocation and reuse

            //Process 24 symbol (s) periods
            for(int s = 0; s < 24; s++)
            {
                //Symbol
                int integral = (int)Math.floor(offset);

                if(integral + 1 >= derivatives.length)
                {
                    System.out.println("Breaking at offset: " + offset);
                    break;
                }

                float fractional = offset - integral;
                score -= LinearInterpolator.calculate(derivatives[integral], derivatives[integral + 1], fractional);

                offset += halfSPS;

                //Inter-symbol transient
                integral = (int)Math.floor(offset);

                if(integral + 1 >= derivatives.length)
                {
                    System.out.println("Breaking at offset: " + offset);
                    break;
                }

                fractional = offset - integral;
                score += LinearInterpolator.calculate(derivatives[integral], derivatives[integral + 1], fractional);
                offset += halfSPS;
            }

            return score;
        }

        /**
         * Calculates a correction update for the equalizer balance when the sync pattern is detected in the
         * sample buffer, using the supplied timing correction argument.  Resamples the sync symbols and compares each
         * soft symbol to the ideal symbol phase to develop average error measurements for balance only.  On initial
         * sync detection, the equalizer settings are applied to the samples in the buffer allowing the symbols to be
         * resampled during coarse sync acquisition.
         *
         * Note: CQPSK (LSM) constellation gain correction is not necessary.
         */
        public Correction getCorrection(double additionalOffset, double timingCorrection, float detectionScore, float optimizationScore)
        {
            double resampleStart = mBufferPointer + mSamplePoint + timingCorrection;
            int resampleStartIntegral = (int)Math.floor(resampleStart);
            float symbol = SYNC_PATTERN_SYMBOLS[23];

            float resampledSoftSymbol = mEqualizer.getEqualizedSymbol(mBuffer[resampleStartIntegral],
                    mBuffer[resampleStartIntegral + 1], resampleStart - resampleStartIntegral);

            float balancePlus3Symbols = 0;
            float balanceMinus3Symbols = resampledSoftSymbol - symbol;
            Dibit resampledDibit = toSymbol(resampledSoftSymbol);
            int bitErrorCount = SYNC_PATTERN_DIBITS[23].getBitErrorFrom(resampledDibit);

            resampleStart -= (23 * mObservedSamplesPerSymbol);
            resampleStartIntegral = (int)Math.floor(resampleStart);

            for(int x = 0; x < 23; x++)
            {
                if(resampleStartIntegral >= 0)
                {
                    symbol = SYNC_PATTERN_SYMBOLS[x];
                    resampledSoftSymbol = mEqualizer.getEqualizedSymbol(mBuffer[resampleStartIntegral],
                            mBuffer[resampleStartIntegral + 1], resampleStart - resampleStartIntegral);
                    resampledDibit = toSymbol(resampledSoftSymbol);
                    bitErrorCount += SYNC_PATTERN_DIBITS[x].getBitErrorFrom(resampledDibit);

                    if(symbol > 0)
                    {
                        balancePlus3Symbols += (resampledSoftSymbol - symbol);
                    }
                    else
                    {
                        balanceMinus3Symbols += (resampledSoftSymbol - symbol);
                    }
                }

                resampleStart += mObservedSamplesPerSymbol;
                resampleStartIntegral = (int)Math.floor(resampleStart);
            }

            balancePlus3Symbols /= 11.0f; //There are 11x Plus 3 and 13x Minus 3 symbols in the sync pattern.
            balanceMinus3Symbols /= 13.0f;

            //Divide the average balance by a negative two to get the balance correction value
            float balanceCorrection = (balancePlus3Symbols + balanceMinus3Symbols) / -2f;

            if(balanceCorrection > SOFT_SYMBOL_QUADRANT_BOUNDARY)
            {
                balanceCorrection -= (float)Math.PI;
            }
            else if(balanceCorrection < -SOFT_SYMBOL_QUADRANT_BOUNDARY)
            {
                balanceCorrection += (float)Math.PI;
            }

            return new Correction(additionalOffset, timingCorrection, balanceCorrection, 0f, detectionScore, optimizationScore, bitErrorCount);
        }

        /**
         * Equalize the symbol by applying balance and multiplying with gain value.
         * @param symbol to equalize.
         * @return equalized symbol
         */
        @Override
        public float equalize(float symbol)
        {
            symbol += mBalance;

            if(symbol > Math.PI)
            {
                symbol -= TWO_PI;
            }
            else if(symbol < -Math.PI)
            {
                symbol += TWO_PI;
            }

            return symbol;
        }


        @Override
        public void process(int copyLength)
        {
            //No-op
        }

        /**
         * LSM modulation varies too much ... don't do the noisy check on it.
         * @param offset into the sample buffer to the last symbol.
         * @return false always
         */
        @Override
        public boolean isNoisy(double offset)
        {
            return false;
        }

        /**
         * Calculates the sync correlation score at the specified offset and samples per symbol interval.
         *
         * Note: for LSM we also use the intra-symbol zero crossing points as inputs to the scoring mechanism due to
         * the weird waveform variations that can cause the optimizer to align to the symbol transition instead of the
         * symbol itself, causing the equalizer to skew too far.
         * @param offset to the final symbol in the soft symbol buffer
         * @param samplesPerSymbol spacing to test for.
         * @return correlation score.
         */
        public float score(double offset, double samplesPerSymbol)
        {
            double samplesPerHalfSymbol = samplesPerSymbol / 2.0;
            int maxPointer = mBuffer.length - 1;
            float softSymbol;

            double pointer = offset - (samplesPerSymbol * 23.0);
            int bufferPointer = (int)Math.floor(pointer);
            double fractional = pointer - bufferPointer;
            double halfPointer, halfFractional;
            int halfBufferPointer;

            float score = 0;


            for(int x = 0; x < 24; x++)
            {
                if(bufferPointer < maxPointer)
                {
//                    softSymbol = mEqualizer.getEqualizedSymbol(mBuffer[bufferPointer], mBuffer[bufferPointer + 1], fractional);
                    softSymbol = LinearInterpolator.calculate(mBuffer[bufferPointer], mBuffer[bufferPointer + 1], fractional);
                    softSymbol = mEqualizer.equalize(softSymbol);
                }
                else
                {
                    softSymbol = 0.0f;
                }

                score += softSymbol * SYNC_PATTERN_SYMBOLS[x];

                pointer += samplesPerSymbol;
                bufferPointer = (int)Math.floor(pointer);
                fractional = pointer - bufferPointer;
            }

            return score;
        }
    }
}
