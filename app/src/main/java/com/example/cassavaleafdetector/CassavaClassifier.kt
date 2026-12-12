package com.example.cassavaleafdetector

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.support.image.ImageProcessor
import org.tensorflow.lite.support.image.TensorImage
import org.tensorflow.lite.support.image.ops.ResizeOp
import org.tensorflow.lite.support.tensorbuffer.TensorBuffer
import java.io.FileInputStream
import java.io.IOException
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * ============================================================================
 * CassavaClassifier
 * ============================================================================
 * Core Machine Learning inference engine for the Cassava Leaf Detector app.
 *
 * Responsibilities:
 * 1. Memory-mapped Model Loading:
 *    - Loads lightweight TensorFlow Lite (.tflite) neural network weights directly
 *      from the Android assets folder into memory without inflating heap memory.
 * 2. Multi-Model Support:
 *    - Base Model (MobileNetV3-Small standard baseline).
 *    - Enhanced Model (MobileNetV3-Small + D-CLAHE + Layerwise Progressive Fine-Tuning).
 *    - D-CLAHE Visualizer Model (generates a visual contrast-enhanced bitmap preview).
 * 3. Preprocessing Pipeline:
 *    - Resizes input camera/gallery bitmaps to 224x224 pixels using bilinear interpolation.
 *    - Normalizes RGB color channels into 32-bit floating point representations.
 * 4. Post-processing & Mathematical Mapping:
 *    - Computes numerically stable Softmax probabilities to prevent float overflow.
 *    - Remaps raw output logits to the application's standardized disease taxonomy.
 * 5. Strict Model Execution:
 *    - Pure, uncompromising execution of compiled TensorFlow Lite binary neural network models.
 */
class CassavaClassifier(private val context: Context) : AutoCloseable {

    // TensorFlow Lite interpreters for executing neural network inference
    private var baseInterpreter: Interpreter? = null
    private var enhancedInterpreter: Interpreter? = null
    private var visualizerInterpreter: Interpreter? = null
    private var gatekeeperInterpreter: Interpreter? = null

    // Flags indicating whether each model was loaded successfully from assets
    var isBaseModelLoaded = false
        private set
    var isEnhancedModelLoaded = false
        private set
    var isVisualizerModelLoaded = false
        private set
    var isGatekeeperModelLoaded = false
        private set

    // File sizes (in KB) tracked for performance and model-complexity reporting
    private var baseModelSizeKb: Long = 0
    private var enhancedModelSizeKb: Long = 0
    private var gatekeeperModelSizeKb: Long = 0

    companion object {
        // Asset filenames for the compiled TensorFlow Lite models
        const val BASE_MODEL_PATH = "model_base.tflite"
        const val ENHANCED_MODEL_PATH = "model_enhanced.tflite"
        const val VISUALIZER_MODEL_PATH = "model_visualizer.tflite"
        const val GATEKEEPER_MODEL_PATH = "cassava_gatekeeper.tflite"

        // Input tensor dimensions required by MobileNetV3
        const val INPUT_IMAGE_WIDTH = 224
        const val INPUT_IMAGE_HEIGHT = 224


        // Stage 1 Gatekeeper decision threshold (calibrated tau = 0.70 from multi-foliage sweep)
        const val GATEKEEPER_THRESHOLD = 0.70f

        // Selective Classification rejection threshold (Geifman & El-Yaniv, 2017; Ramcharan et al., 2019)
        const val CONFIDENCE_THRESHOLD = 0.60f

        /**
         * Standard disease taxonomy index used across the entire application:
         * Index 0: Cassava Bacterial Blight (CBB)
         * Index 1: Cassava Brown Streak Disease (CBSD)
         * Index 2: Cassava Green Mottle (CGM)
         * Index 3: Cassava Mosaic Disease (CMD)
         * Index 4: Healthy Leaf
         */
        val LABELS = listOf(
            "Cassava Bacterial Blight (CBB)",
            "Cassava Brown Streak Disease (CBSD)",
            "Cassava Green Mottle (CGM)",
            "Cassava Mosaic Disease (CMD)",
            "Healthy"
        )

        /**
         * Clinical disease descriptions presented to users upon diagnosis.
         */
        val DESCRIPTIONS = listOf(
            "CBB is caused by bacteria (Xanthomonas axonopodis pv. manihotis). It leads to leaf wilting, angular water-soaked spots on leaves, and defoliation. Symptoms also include gum exudation on stems.",
            "CBSD is a viral disease that causes yellow chlorosis along lateral veins of leaves, brown streaks on stems, and dry rot in roots, making them inedible.",
            "CGM is caused by green spider mites (Mononychellus tanajoa). It results in yellow spots, leaf curling, mottling, and stunted growth of shoots, reducing leaf size.",
            "CMD is a viral disease transmitted by whiteflies (Bemisia tabaci). It causes severe leaf mosaic, curling, distortion, chlorosis, and general stunting of the plant.",
            "The leaf shows no signs of disease. It has healthy green coloring, standard shape, and no lesions, streaks, or spots."
        )

        /**
         * Agronomic management and treatment recommendations for diagnosed conditions.
         */
        val TREATMENTS = listOf(
            "Use disease-free planting materials. Implement crop rotation. Destroy infected crop residues. Plant resistant cassava varieties.",
            "Select resistant cultivars. Control whitefly vectors. Use virus-tested stem cuttings. Remove and burn infected plants early.",
            "Introduce natural predators (like predatory mites). Use overhead irrigation to wash away mites. Plant resistant cassava cultivars.",
            "Implement rogueing (removing infected plants). Plant CMD-resistant varieties. Avoid planting near infected cassava fields.",
            "Continue regular watering and weeding. Monitor regularly for pests and early signs of leaf discoloration. Ensure proper soil nutrients."
        )
    }

    init {
        // Initialize Base Model interpreter
        try {
            val baseFd = context.assets.openFd(BASE_MODEL_PATH)
            baseModelSizeKb = baseFd.length / 1024
            val baseBuffer = loadModelFile(BASE_MODEL_PATH)
            val options = Interpreter.Options()
            baseInterpreter = Interpreter(baseBuffer, options)
            isBaseModelLoaded = true
        } catch (e: Exception) {
            e.printStackTrace()
            isBaseModelLoaded = false
        }

        // Initialize Enhanced Model interpreter
        try {
            val enhancedFd = context.assets.openFd(ENHANCED_MODEL_PATH)
            enhancedModelSizeKb = enhancedFd.length / 1024
            val enhancedBuffer = loadModelFile(ENHANCED_MODEL_PATH)
            val options = Interpreter.Options()
            enhancedInterpreter = Interpreter(enhancedBuffer, options)
            isEnhancedModelLoaded = true
        } catch (e: Exception) {
            e.printStackTrace()
            isEnhancedModelLoaded = false
        }

        // Initialize D-CLAHE visualizer model interpreter
        try {
            val visualizerBuffer = loadModelFile(VISUALIZER_MODEL_PATH)
            val options = Interpreter.Options()
            visualizerInterpreter = Interpreter(visualizerBuffer, options)
            isVisualizerModelLoaded = true
        } catch (e: Exception) {
            e.printStackTrace()
            isVisualizerModelLoaded = false
        }

        // Initialize Stage 1 Gatekeeper binary model interpreter
        try {
            val gatekeeperFd = context.assets.openFd(GATEKEEPER_MODEL_PATH)
            gatekeeperModelSizeKb = gatekeeperFd.length / 1024
            val gatekeeperBuffer = loadModelFile(GATEKEEPER_MODEL_PATH)
            val options = Interpreter.Options()
            gatekeeperInterpreter = Interpreter(gatekeeperBuffer, options)
            isGatekeeperModelLoaded = true
        } catch (e: Exception) {
            e.printStackTrace()
            isGatekeeperModelLoaded = false
        }
    }

    /**
     * Memory-maps a TFLite file directly from the app's asset directory into memory.
     * MappedByteBuffer allows virtual memory page mapping, preventing duplicate in-memory copies
     * and speeding up model initialization without inflating garbage-collected Android heap space.
     */
    @Throws(IOException::class)
    private fun loadModelFile(path: String): MappedByteBuffer {
        val fileDescriptor = context.assets.openFd(path)
        val inputStream = FileInputStream(fileDescriptor.fileDescriptor)
        val fileChannel = inputStream.channel
        val startOffset = fileDescriptor.startOffset
        val declaredLength = fileDescriptor.declaredLength
        return fileChannel.map(FileChannel.MapMode.READ_ONLY, startOffset, declaredLength)
    }

    /**
     * Checks whether an asset file exists in the application's assets bundle.
     */
    fun assetExists(path: String): Boolean {
        return try {
            val fd = context.assets.openFd(path)
            fd.close()
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Returns the asset file path for the Base model of a specific random seed (e.g. 42, 123, 626, 819, 999).
     * Falls back to standard [BASE_MODEL_PATH] if the seed-specific model is not present in assets.
     */
    fun getBaseModelPathForSeed(seed: Int): String {
        val seedPath = "model_base_$seed.tflite"
        return if (assetExists(seedPath)) seedPath else BASE_MODEL_PATH
    }

    /**
     * Returns the asset file path for the Enhanced model of a specific random seed (e.g. 42, 123, 626, 819, 999).
     * Falls back to standard [ENHANCED_MODEL_PATH] if the seed-specific model is not present in assets.
     */
    fun getEnhancedModelPathForSeed(seed: Int): String {
        val seedPath = "model_enhanced_$seed.tflite"
        return if (assetExists(seedPath)) seedPath else ENHANCED_MODEL_PATH
    }

    /**
     * Retrieves the file size in Kilobytes of an asset file.
     */
    fun getAssetSizeKb(assetPath: String): Long {
        return try {
            val fd = context.assets.openFd(assetPath)
            val size = fd.length / 1024
            fd.close()
            size
        } catch (e: Exception) {
            0L
        }
    }

    /**
     * Loads a standalone [Interpreter] directly from the specified asset path.
     * Callers are responsible for calling [Interpreter.close] when finished to free native memory.
     */
    fun loadInterpreter(assetPath: String): Interpreter? {
        return try {
            val buffer = loadModelFile(assetPath)
            val options = Interpreter.Options()
            Interpreter(buffer, options)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    /**
     * Public execution runner for an arbitrary [Interpreter] (used for multi-seed batch runs).
     */
    fun runInterpreter(
        interpreter: Interpreter?,
        bitmap: Bitmap,
        modelSizeKb: Long = 0
    ): ModelResult? {
        return runModel(interpreter, bitmap, interpreter != null, modelSizeKb)
    }


    /**
     * Holds Stage 1 binary gatekeeper inference outcome.
     *
     * @property isCassava True if sigmoid probability meets or exceeds [GATEKEEPER_THRESHOLD].
     * @property probability Raw sigmoid probability [0.0 - 1.0] of being a cassava leaf.
     * @property inferenceTimeMs Latency of the gatekeeper inference in milliseconds.
     */
    data class GatekeeperResult(
        val isCassava: Boolean,
        val probability: Float,
        val inferenceTimeMs: Long
    )

    /**
     * Holds individual diagnostic inference output from a single model.
     */
    data class ModelResult(
        val label: String,                 // Human-readable disease title
        val confidence: Float,             // Top-1 Softmax probability [0.0 - 1.0]
        val index: Int,                    // Standard taxonomy index (0-4)
        val inferenceTimeMs: Long,         // Latency in milliseconds
        val modelSizeKb: Long = 0,         // File size on disk in Kilobytes
        val inputShape: String = "",       // Expected tensor dimensions (e.g. 1x224x224x3)
        val dataType: String = "",         // Numerical data type (e.g. FLOAT32)
        val warning: String? = null,       // Ambiguity warning if secondary class probability is elevated
        val probabilities: FloatArray? = null // Softmax probabilities for all 5 classes
    )

    /**
     * Holds the combined comparative output of both Base and Enhanced models for thesis evaluation.
     */
    data class ComparisonResult(
        val baseResult: ModelResult,
        val enhancedResult: ModelResult,
        val description: String,
        val treatment: String,
        val enhancedBitmap: Bitmap? = null,
        val gatekeeperResult: GatekeeperResult? = null
    )

    /**
     * Executes Stage 1 binary gatekeeper inference on the input [bitmap].
     * Determines whether the presented image is a cassava leaf before proceeding to disease classification.
     *
     * Preprocessing:
     * - Resizes image to 224x224 using bilinear interpolation.
     * - Model includes an internal Rescaling(1/127.5, -1.0) layer, so raw pixel floats [0.0, 255.0]
     *   from TensorImage.load(bitmap) are fed directly.
     *
     * Output:
     * - Output tensor is [1, 1] FLOAT32 with Sigmoid probability in [0.0, 1.0].
     * - Evaluated against [GATEKEEPER_THRESHOLD] (0.70f).
     */
    fun checkGatekeeper(bitmap: Bitmap): GatekeeperResult {
        if (!isGatekeeperModelLoaded || gatekeeperInterpreter == null) {
            // Graceful fallback if gatekeeper model is not loaded
            return GatekeeperResult(isCassava = true, probability = 1.0f, inferenceTimeMs = 0)
        }

        try {
            val startTime = SystemClock.uptimeMillis()

            val imageProcessor = ImageProcessor.Builder()
                .add(ResizeOp(INPUT_IMAGE_WIDTH, INPUT_IMAGE_HEIGHT, ResizeOp.ResizeMethod.BILINEAR))
                .build()

            var tensorImage = TensorImage(org.tensorflow.lite.DataType.FLOAT32)
            tensorImage.load(bitmap)
            tensorImage = imageProcessor.process(tensorImage)

            val outputBuffer = TensorBuffer.createFixedSize(intArrayOf(1, 1), org.tensorflow.lite.DataType.FLOAT32)
            gatekeeperInterpreter!!.run(tensorImage.buffer, outputBuffer.buffer.rewind())

            val endTime = SystemClock.uptimeMillis()
            val inferenceTime = endTime - startTime

            val probability = outputBuffer.floatArray[0].coerceIn(0.0f, 1.0f)
            val isCassava = probability >= GATEKEEPER_THRESHOLD

            return GatekeeperResult(
                isCassava = isCassava,
                probability = probability,
                inferenceTimeMs = inferenceTime
            )
        } catch (e: Exception) {
            e.printStackTrace()
            // In case of inference failure, fail-open with logging so as not to block app
            return GatekeeperResult(isCassava = true, probability = 1.0f, inferenceTimeMs = 0)
        }
    }

    /**
     * Executes classification on the given input leaf [bitmap].
     * Runs both the Base Model and the Enhanced Model, and optionally runs the
     * D-CLAHE visualizer model to generate an enhanced contrast preview image.
     */
    fun classifyImage(bitmap: Bitmap, gatekeeperResult: GatekeeperResult? = null): ComparisonResult {
        if (!isBaseModelLoaded || baseInterpreter == null) {
            throw IllegalStateException("Base model ($BASE_MODEL_PATH) is not loaded or missing from assets.")
        }
        if (!isEnhancedModelLoaded || enhancedInterpreter == null) {
            throw IllegalStateException("Enhanced model ($ENHANCED_MODEL_PATH) is not loaded or missing from assets.")
        }

        // Run Base Model
        val baseResult = runModel(baseInterpreter, bitmap, isBaseModelLoaded, baseModelSizeKb)
            ?: throw IllegalStateException("Failed to execute inference on Base Model ($BASE_MODEL_PATH).")

        // Run Enhanced Model
        val enhancedResult = runModel(enhancedInterpreter, bitmap, isEnhancedModelLoaded, enhancedModelSizeKb)
            ?: throw IllegalStateException("Failed to execute inference on Enhanced Model ($ENHANCED_MODEL_PATH).")

        // Generate D-CLAHE enhanced visualization preview if the visualizer interpreter is loaded
        val enhancedBitmap = if (isVisualizerModelLoaded && visualizerInterpreter != null) {
            runVisualizer(visualizerInterpreter!!, bitmap)
        } else {
            null
        }

        // Prepare disease description and check for borderline class warnings
        var finalDescription = DESCRIPTIONS[enhancedResult.index]
        if (enhancedResult.warning != null) {
            finalDescription = "⚠️ ${enhancedResult.warning}\n\n$finalDescription"
        }

        return ComparisonResult(
            baseResult = baseResult,
            enhancedResult = enhancedResult,
            description = finalDescription,
            treatment = TREATMENTS[enhancedResult.index],
            enhancedBitmap = enhancedBitmap,
            gatekeeperResult = gatekeeperResult
        )
    }

    /**
     * Runs the D-CLAHE visualizer model on the input bitmap.
     * Produces a 224x224 contrast-enhanced preview bitmap reflecting the D-CLAHE transformation.
     */
    private fun runVisualizer(interpreter: Interpreter, bitmap: Bitmap): Bitmap? {
        try {
            // Step 1: Preprocess bitmap into 224x224 FLOAT32 TensorImage
            val imageProcessor = ImageProcessor.Builder()
                .add(ResizeOp(INPUT_IMAGE_WIDTH, INPUT_IMAGE_HEIGHT, ResizeOp.ResizeMethod.BILINEAR))
                .build()

            var tensorImage = TensorImage(org.tensorflow.lite.DataType.FLOAT32)
            tensorImage.load(bitmap)
            tensorImage = imageProcessor.process(tensorImage)

            // Step 2: Allocate fixed output buffer for 1x224x224x3 FLOAT32 image
            val outputBuffer = TensorBuffer.createFixedSize(
                intArrayOf(1, INPUT_IMAGE_WIDTH, INPUT_IMAGE_HEIGHT, 3),
                org.tensorflow.lite.DataType.FLOAT32
            )

            // Step 3: Run inference
            interpreter.run(tensorImage.buffer, outputBuffer.buffer.rewind())

            // Step 4: Convert normalized [0.0, 1.0] RGB float channels back to 32-bit ARGB pixels
            val floatArray = outputBuffer.floatArray
            val outBitmap = Bitmap.createBitmap(INPUT_IMAGE_WIDTH, INPUT_IMAGE_HEIGHT, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(INPUT_IMAGE_WIDTH * INPUT_IMAGE_HEIGHT)
            for (i in 0 until INPUT_IMAGE_WIDTH * INPUT_IMAGE_HEIGHT) {
                val r = (floatArray[i * 3] * 255).toInt().coerceIn(0, 255)
                val g = (floatArray[i * 3 + 1] * 255).toInt().coerceIn(0, 255)
                val b = (floatArray[i * 3 + 2] * 255).toInt().coerceIn(0, 255)
                pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            outBitmap.setPixels(pixels, 0, INPUT_IMAGE_WIDTH, 0, 0, INPUT_IMAGE_WIDTH, INPUT_IMAGE_HEIGHT)
            return outBitmap
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        }
    }

    /**
     * Executes inference on an active TFLite interpreter for the given input [bitmap].
     *
     * Preprocessing:
     * - Resizes image to 224x224 using bilinear interpolation.
     * - Converts pixel colors to 32-bit float values.
     *
     * Postprocessing:
     * - Evaluates model output logits.
     * - Applies numerically stable Softmax normalization:
     *     P(i) = exp(z_i - max(z)) / sum(exp(z_j - max(z)))
     * - Maps class output index to standard taxonomy order.
     */
    private fun runModel(
        interpreter: Interpreter?,
        bitmap: Bitmap,
        isLoaded: Boolean,
        modelSizeKb: Long
    ): ModelResult? {
        if (!isLoaded || interpreter == null) return null

        try {
            val startTime = SystemClock.uptimeMillis()

            val inputTensor = interpreter.getInputTensor(0)
            val inputShapeStr = inputTensor.shape().joinToString("x")
            val inputDataType = inputTensor.dataType().name

            // Preprocess: Bilinear resize to 224x224 FLOAT32
            val imageProcessor = ImageProcessor.Builder()
                .add(ResizeOp(INPUT_IMAGE_WIDTH, INPUT_IMAGE_HEIGHT, ResizeOp.ResizeMethod.BILINEAR))
                .build()

            var tensorImage = TensorImage(org.tensorflow.lite.DataType.FLOAT32)
            tensorImage.load(bitmap)
            tensorImage = imageProcessor.process(tensorImage)

            val outputTensor = interpreter.getOutputTensor(0)
            val outputShape = outputTensor.shape()
            val numClasses = outputShape[1]

            val outputBuffer = TensorBuffer.createFixedSize(outputShape, outputTensor.dataType())

            // Execute TFLite forward pass
            interpreter.run(tensorImage.buffer, outputBuffer.buffer.rewind())

            val endTime = SystemClock.uptimeMillis()
            val inferenceTime = endTime - startTime

            val outputArray = outputBuffer.floatArray

            // Find maximum logit value and argmax index
            var maxIndex = 0
            var maxVal = outputArray[0]
            for (i in 1 until outputArray.size) {
                if (outputArray[i] > maxVal) {
                    maxVal = outputArray[i]
                    maxIndex = i
                }
            }

            // Calculate raw sum to check if output is already Softmax probabilities or raw logits
            var rawSum = 0f
            for (v in outputArray) {
                rawSum += v
            }

            val probs = FloatArray(outputArray.size)
            if (rawSum in 0.9f..1.1f && maxVal <= 1.0f) {
                // Output is already Softmax probabilities
                for (i in outputArray.indices) probs[i] = outputArray[i]
            } else if (maxVal > 1.0f && rawSum > 10f) {
                // Output is 8-bit quantized [0..255]
                for (i in outputArray.indices) probs[i] = outputArray[i] / 255.0f
            } else {
                // Raw logits: Apply numerically stable Softmax
                var expSum = 0f
                for (v in outputArray) {
                    expSum += Math.exp((v - maxVal).toDouble()).toFloat()
                }
                for (i in outputArray.indices) {
                    probs[i] = (Math.exp((outputArray[i] - maxVal).toDouble()) / expSum).toFloat()
                }
            }

            /**
             * Class Taxonomy Remapping Rationale:
             *
             * If numClasses == 3:
             *   Model trained on 3 classes: [0: CBB, 1: CBSD, 2: Healthy]
             *   App LABELS order:           [0: CBB, 1: CBSD, 2: CGM, 3: CMD, 4: Healthy]
             *   Mapping: 0 -> 0 (CBB), 1 -> 1 (CBSD), 2 -> 4 (Healthy)
             *
             * If numClasses == 5:
             *   TensorFlow image_dataset_from_directory sorts classes alphabetically by directory name:
             *     Index 0: "cbb"
             *     Index 1: "cbsd"
             *     Index 2: "healthy"
             *     Index 3: "cmd"
             *     Index 4: "cgm"
             *   App LABELS standard order:
             *     Index 0: CBB
             *     Index 1: CBSD
             *     Index 2: CGM
             *     Index 3: CMD
             *     Index 4: Healthy
             *   Mapping:
             *     Model 0 (cbb)     -> App 0 (CBB)
             *     Model 1 (cbsd)    -> App 1 (CBSD)
             *     Model 2 (healthy) -> App 4 (Healthy)
             *     Model 3 (cmd)     -> App 3 (CMD)
             *     Model 4 (cgm)     -> App 2 (CGM)
             */
            val mappedIndex = if (numClasses == 3) {
                when (maxIndex) {
                    0 -> 0 // CBB
                    1 -> 1 // CBSD
                    2 -> 4 // Healthy
                    else -> 4
                }
            } else {
                when (maxIndex) {
                    0 -> 0 // CBB
                    1 -> 1 // CBSD
                    2 -> 4 // Healthy
                    3 -> 3 // CMD
                    4 -> 2 // CGM
                    else -> 4
                }
            }

            // Remap probabilities to standard 5-class distribution
            val mappedProbs = FloatArray(5)
            if (numClasses == 3) {
                mappedProbs[0] = probs[0] // CBB
                mappedProbs[1] = probs[1] // CBSD
                mappedProbs[2] = 0f       // CGM
                mappedProbs[3] = 0f       // CMD
                mappedProbs[4] = probs[2] // Healthy
            } else {
                mappedProbs[0] = probs[0] // CBB
                mappedProbs[1] = probs[1] // CBSD
                mappedProbs[2] = probs[4] // CGM
                mappedProbs[3] = probs[3] // CMD
                mappedProbs[4] = probs[2] // Healthy
            }

            val confidence = probs[maxIndex]

            // Borderline condition warning: If predicted Healthy (model index 2),
            // but CMD or CGM has >35% probability, alert the user of early infection signs.
            var warning: String? = null
            if (numClasses == 5 && maxIndex == 2) {
                if (probs[3] > 0.35f) {
                    warning = "Likely Healthy, but watch out for Mosaic Disease (${(probs[3] * 100).toInt()}% probability detected)."
                } else if (probs[4] > 0.35f) {
                    warning = "Likely Healthy, but watch out for Green Mottle (${(probs[4] * 100).toInt()}% probability detected)."
                }
            }

            return ModelResult(
                label = LABELS[mappedIndex],
                confidence = confidence.coerceIn(0.01f, 0.99f),
                index = mappedIndex,
                inferenceTimeMs = inferenceTime,
                modelSizeKb = modelSizeKb,
                inputShape = inputShapeStr,
                dataType = inputDataType,
                warning = warning,
                probabilities = mappedProbs
            )
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        }
    }

    /**
     * Releases native TFLite interpreter C++ resources and closes active file handles.
     */
    override fun close() {
        try {
            baseInterpreter?.close()
            baseInterpreter = null
            enhancedInterpreter?.close()
            enhancedInterpreter = null
            visualizerInterpreter?.close()
            visualizerInterpreter = null
            gatekeeperInterpreter?.close()
            gatekeeperInterpreter = null
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
