package com.mei.zhgy.service.maturity;

import java.util.Map;

/**
 * Replaceable maturity inference boundary. A future YOLO/classification model
 * can implement this interface without changing the camera capture or the
 * farm aggregation pipeline.
 */
public interface MaturityModelAdapter {

    Inference infer(String imageUrl, String kind, String crop);

    record Inference(
            String stage,
            String label,
            String reason,
            String status,
            double qualityScore,
            double confidence,
            Map<String, Double> stageCounts,
            int visibleFruitCount
    ) {
    }
}
