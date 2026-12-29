/*
 * Copyright (C) 2026 Kevin Buzeau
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
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
#include <opencv2/imgproc/imgproc.hpp>
#include <opencv2/imgproc/imgproc_c.h>
#include <stdexcept>

#include "text_detector.hpp"
#include "paddle_db_crop.hpp"
#include "paddle_db_lines.hpp"
#include "paddle_db_padding.hpp"
#include "../text_matcher_debugger.hpp"
#include "../../../../logs/log.h"

using namespace smartautoclicker;

bool TextDetector::init(const std::string& modelPath) {
    if (runtimeConfig.ncnnTuning) {
        ncnnDetector->opt.num_threads = 2;
        ncnnDetector->opt.use_packing_layout = true;
        ncnnDetector->opt.lightmode = true;
    }

    std::string paramPath = modelPath + "/det.ncnn.param";
    std::string binPath = modelPath + "/det.ncnn.bin";

    int paramResult = ncnnDetector->load_param(paramPath.c_str());
    int binResult = ncnnDetector->load_model(binPath.c_str());

    if (paramResult != 0 || binResult != 0) {
        LOGE("TextDetector", "Can't load detection model from %s", modelPath.c_str());
        isInitialized = false;
        return false;
    }

    isInitialized = true;
    return true;
}

void TextDetector::setRuntimeConfig(const OcrRuntimeConfig& config) {
    runtimeConfig = config;
    // Never mutate ncnn::Net load-time options (num_threads, use_packing_layout) after load_model():
    // changing packing/thread counts post-load causes weight layout mismatch / crash in ncnn-20260113.
    if (ncnnDetector && !isInitialized) {
        ncnnDetector->opt.num_threads = config.ncnnTuning ? 2 : 4;
        ncnnDetector->opt.use_packing_layout = config.ncnnTuning;
        ncnnDetector->opt.lightmode = config.ncnnTuning;
    }
}

std::vector<std::vector<TextDetectorResult>> TextDetector::detectTextsAtlas(
        const std::vector<cv::Mat>& rgbScreenCrops,
        OcrRuntimeStats& stats)
{
    std::vector<std::vector<TextDetectorResult>> allResults(rgbScreenCrops.size());
    if (rgbScreenCrops.empty()) return allResults;

    // Fallback directly to standalone path when disabled or only 1 ROI.
    if (!runtimeConfig.dbnetAtlas || rgbScreenCrops.size() < 2) {
        for (size_t i = 0; i < rgbScreenCrops.size(); ++i) {
            ++stats.dbnetCalls;
            allResults[i] = detectText(rgbScreenCrops[i]);
        }
        return allResults;
    }

    std::vector<AtlasRoiRequest> reqs;
    std::vector<cv::Mat> scaledCrops(rgbScreenCrops.size());
    reqs.reserve(rgbScreenCrops.size());
    constexpr float kMean = 127.5f;
    constexpr float kInvStd = 1.0f / 127.5f;
    const float detScale = std::clamp(runtimeConfig.atlasDetScale, 0.5f, 1.0f);

    for (size_t i = 0; i < rgbScreenCrops.size(); ++i) {
        const cv::Mat& orig = rgbScreenCrops[i];
        if (orig.empty()) continue;
        if (detScale < 0.999f) {
            const int sw = std::max(32, static_cast<int>(std::round(orig.cols * detScale)));
            const int sh = std::max(32, static_cast<int>(std::round(orig.rows * detScale)));
            cv::resize(orig, scaledCrops[i], cv::Size(sw, sh), 0, 0, cv::INTER_AREA);
        } else {
            scaledCrops[i] = orig;
        }
        const cv::Mat& crop = scaledCrops[i];
        const auto edgeColors = paddleDbEstimateEdgeBackgroundColors(
                crop.cols, crop.rows,
                [&](int x, int y) -> RgbSample {
                    const cv::Vec3b& px = crop.at<cv::Vec3b>(y, x);
                    return {px[0], px[1], px[2]};
                });
        reqs.push_back(AtlasRoiRequest{
                static_cast<int>(i),
                crop.cols,
                crop.rows,
                (edgeColors.fallback.r - kMean) * kInvStd,
                (edgeColors.fallback.g - kMean) * kInvStd,
                (edgeColors.fallback.b - kMean) * kInvStd,
        });
    }

    const auto batches = ocrPlanDbNetAtlases(reqs, /*gutterPx=*/16, PADDLE_DB_MAX_SIDE, 480);
    for (const auto& batch : batches) {
        if (batch.placements.size() < 2) {
            const int idx = batch.placements.front().roiIndex;
            ++stats.dbnetCalls;
            allResults[static_cast<size_t>(idx)] = detectText(rgbScreenCrops[static_cast<size_t>(idx)]);
            continue;
        }

        // Fill atlas canvas once with neutral dark pad, then each ROI's edge-matched gutter.
        atlasChwBuffer.ensureSize(batch.canvasWidth, batch.canvasHeight);
        ocrFillChwRect(atlasChwBuffer, 0, 0, batch.canvasWidth, batch.canvasHeight, -1.f, -1.f, -1.f);

        for (const auto& p : batch.placements) {
            const cv::Mat& crop = scaledCrops[static_cast<size_t>(p.roiIndex)];
            const auto& req = reqs[static_cast<size_t>(p.roiIndex)];
            const int gx0 = std::max(0, p.atlasX - p.gutterPx / 2);
            const int gy0 = std::max(0, p.atlasY - p.gutterPx / 2);
            const int gx1 = std::min(batch.canvasWidth, p.atlasX + p.scaledW + p.gutterPx / 2);
            const int gy1 = std::min(batch.canvasHeight, p.atlasY + p.scaledH + p.gutterPx / 2);
            ocrFillChwRect(atlasChwBuffer, gx0, gy0, gx1 - gx0, gy1 - gy0, req.padR, req.padG, req.padB);
            ocrFusedResizeNormalizeChw(
                    crop.data, crop.step, crop.cols, crop.rows, crop.channels(),
                    atlasChwBuffer, p.atlasX, p.atlasY, p.scaledW, p.scaledH);
        }

        ncnn::Mat input(batch.canvasWidth, batch.canvasHeight, 3, atlasChwBuffer.data.data());
        ncnn::Extractor extractor = ncnnDetector->create_extractor();
        if (usePooledAllocators) {
            extractor.set_blob_allocator(&blobAllocator);
            extractor.set_workspace_allocator(&workspaceAllocator);
            extractor.set_light_mode(true);
        } else if (runtimeConfig.ncnnTuning) {
            extractor.set_light_mode(true);
        }
        ncnn::Mat output;
        ++stats.dbnetCalls;
        ++stats.dbnetAtlasBatches;
        if (extractor.input("in0", input) != 0 || extractor.extract("out0", output) != 0 ||
            output.empty() || output.w < batch.canvasWidth || output.h < batch.canvasHeight) {
            // Fail closed: run isolated DBNet for every ROI in this batch.
            for (const auto& p : batch.placements) {
                ++stats.dbnetAtlasFallbacks;
                ++stats.dbnetCalls;
                allResults[static_cast<size_t>(p.roiIndex)] = detectText(rgbScreenCrops[static_cast<size_t>(p.roiIndex)]);
            }
            continue;
        }

        const auto demuxed = ocrDemuxAtlasScoreMap(
                batch, reinterpret_cast<const float*>(output.data), static_cast<size_t>(output.w));

        for (const auto& rb : demuxed) {
            const size_t idx = static_cast<size_t>(rb.roiIndex);
            if (rb.needsIsolatedFallback) {
                ++stats.dbnetAtlasFallbacks;
                ++stats.dbnetCalls;
                allResults[idx] = detectText(rgbScreenCrops[idx]);
                continue;
            }
            std::vector<cv::Rect> boxes;
            boxes.reserve(rb.boxes.size());
            const cv::Mat& orig = rgbScreenCrops[idx];
            const cv::Mat& sc = scaledCrops[idx];
            const float sx = static_cast<float>(orig.cols) / static_cast<float>(std::max(1, sc.cols));
            const float sy = static_cast<float>(orig.rows) / static_cast<float>(std::max(1, sc.rows));
            for (const auto& b : rb.boxes) {
                const cv::Rect rawRect(b.x, b.y, b.width, b.height);
                const cv::Rect exp = paddleDbExpandedCrop(
                        rawRect, sc.cols, sc.rows,
                        static_cast<float>(b.width), static_cast<float>(b.height));
                const PaddleDbRect mapped = paddleDbScaleBoxOutward(
                        {exp.x, exp.y, exp.width, exp.height}, sx, sy, orig.cols, orig.rows);
                if (mapped.width > 0 && mapped.height > 0) {
                    boxes.emplace_back(mapped.x, mapped.y, mapped.width, mapped.height);
                }
            }
            allResults[idx] = formatResults(orig, boxes);
        }
    }

    return allResults;
}

std::vector<TextDetectorResult> TextDetector::detectText(const cv::Mat& rgbScreenCrop) {
    // Resize screen image for optimal detection, then center inside a
    // stride-32 canvas surrounded by background-matched padding on all 4 sides.
    const auto layout = paddleDbCenteredInputLayout(rgbScreenCrop.cols, rgbScreenCrop.rows);
    const cv::Size resizedSize(layout.resizedWidth, layout.resizedHeight);
    cv::Mat resized;
    cv::resize(rgbScreenCrop, resized, resizedSize);

    const auto edgeColors = paddleDbEstimateEdgeBackgroundColors(
            resized.cols,
            resized.rows,
            [&](int x, int y) -> RgbSample {
                const cv::Vec3b& px = resized.at<cv::Vec3b>(y, x);
                return {px[0], px[1], px[2]};
            });

    auto toScalar = [](const RgbSample& s) { return cv::Scalar(s.r, s.g, s.b); };
    const cv::Scalar fallbackScalar = toScalar(edgeColors.fallback);
    cv::Mat padded(layout.paddedHeight, layout.paddedWidth, CV_8UC3, fallbackScalar);

    const int contentLeft = layout.contentX;
    const int contentTop = layout.contentY;
    const int contentRight = contentLeft + resizedSize.width;
    const int contentBottom = contentTop + resizedSize.height;

    if (contentTop > 0) {
        padded(cv::Rect(contentLeft, 0, resizedSize.width, contentTop)).setTo(toScalar(edgeColors.top));
    }
    if (contentBottom < layout.paddedHeight) {
        padded(cv::Rect(contentLeft, contentBottom, resizedSize.width, layout.paddedHeight - contentBottom))
                .setTo(toScalar(edgeColors.bottom));
    }
    if (contentLeft > 0) {
        padded(cv::Rect(0, contentTop, contentLeft, resizedSize.height)).setTo(toScalar(edgeColors.left));
    }
    if (contentRight < layout.paddedWidth) {
        padded(cv::Rect(contentRight, contentTop, layout.paddedWidth - contentRight, resizedSize.height))
                .setTo(toScalar(edgeColors.right));
    }

    const cv::Rect contentRect(contentLeft, contentTop, resizedSize.width, resizedSize.height);
    resized.copyTo(padded(contentRect));

    // Run text detection
    ncnn::Mat detectionOutput;
    detectText(padded, detectionOutput);

    if (detectionOutput.w < contentLeft + resizedSize.width ||
            detectionOutput.h < contentTop + resizedSize.height) {
        throw std::runtime_error("OCR text detection returned an invalid score map size");
    }

    // Slice back to the real search region before thresholding/contours so
    // padding provides clean border context without shifting coordinates.
    cv::Mat fullScoreMap(detectionOutput.h, detectionOutput.w, CV_32FC1, (void*)detectionOutput.data);
    cv::Mat scoreMap = fullScoreMap(contentRect);

    // Scaling factor for detection -> original.
    float scaleX = static_cast<float>(rgbScreenCrop.cols) / static_cast<float>(resizedSize.width);
    float scaleY = static_cast<float>(rgbScreenCrop.rows) / static_cast<float>(resizedSize.height);

    if (runtimeConfig.fastPostProc) {
        const auto fastBoxes = ocrFastExtractLineBoxes(
                reinterpret_cast<const float*>(scoreMap.data),
                scoreMap.step / sizeof(float),
                scoreMap.cols,
                scoreMap.rows);
        std::vector<cv::Rect> rawBoxes;
        std::vector<cv::Rect> expandedBoxes;
        rawBoxes.reserve(fastBoxes.size());
        expandedBoxes.reserve(fastBoxes.size());
        for (const auto& b : fastBoxes) {
            cv::Rect lb(b.x, b.y, b.width, b.height);
            rawBoxes.push_back(lb);
            expandedBoxes.push_back(paddleDbExpandedCrop(
                    lb, resizedSize.width, resizedSize.height,
                    static_cast<float>(b.width), static_cast<float>(b.height)));
        }
        std::vector<cv::Rect> boundingBoxes;
        boundingBoxes.reserve(expandedBoxes.size());
        for (const auto& bb : paddleDbSeparateNeighborCrops(rawBoxes, expandedBoxes)) {
            const PaddleDbRect mapped = paddleDbScaleBoxOutward(
                    {bb.x, bb.y, bb.width, bb.height}, scaleX, scaleY,
                    rgbScreenCrop.cols, rgbScreenCrop.rows);
            cv::Rect originalBox(mapped.x, mapped.y, mapped.width, mapped.height);
            if (originalBox.width > 0 && originalBox.height > 0) boundingBoxes.push_back(originalBox);
        }
        return formatResults(rgbScreenCrop, boundingBoxes);
    }

    cv::Mat rawBinary;
    cv::Mat binaryResults = processDetectionOutput(scoreMap, rawBinary);
    auto contours = findContours(binaryResults);
    LOGD("TextDetector", "Contours found: %zu", contours.size());

    // Remove irrelevant results
    auto filteredContours = filterContours(contours, scoreMap, resizedSize);
    // Get bounding boxes in original coordinates
    auto boundingBoxes = getBoundingBoxes(filteredContours, rawBinary, rgbScreenCrop, resizedSize, scaleX, scaleY);
    // Format output results
    auto results = formatResults(rgbScreenCrop, boundingBoxes);

    // Debugging (does nothing in release builds)
    saveScoreMap(scoreMap);
    saveBinaryMap(binaryResults);
    saveVisualDebug(rgbScreenCrop, contours, scaleX, scaleY);
    saveCrops(results);

    return results;
}

void TextDetector::detectText(const cv::Mat &paddedRgb, ncnn::Mat& output) const {
    // Create ncnn input mat
    ncnn::Mat input = ncnn::Mat::from_pixels(
            paddedRgb.data,
            ncnn::Mat::PIXEL_RGB,
            paddedRgb.cols,
            paddedRgb.rows);

    // Normalize
    input.substract_mean_normalize(meanVals, normVals);

    // Inference
    ncnn::Extractor extractor = ncnnDetector->create_extractor();
    if (usePooledAllocators) {
        extractor.set_blob_allocator(&blobAllocator);
        extractor.set_workspace_allocator(&workspaceAllocator);
        extractor.set_light_mode(true);
    } else if (runtimeConfig.ncnnTuning) {
        extractor.set_light_mode(true);
    }
    if (extractor.input("in0", input) != 0 || extractor.extract("out0", output) != 0) {
        throw std::runtime_error("OCR text detection inference failed");
    }
    if (output.empty() || output.c != 1 || output.elempack != 1 || output.elemsize != sizeof(float) ||
            (output.dims != 2 && output.dims != 3)) {
        throw std::runtime_error("OCR text detection returned an invalid score map");
    }
}

cv::Mat TextDetector::processDetectionOutput(const cv::Mat& scoreMap, cv::Mat& rawBinary) {
    // Keep the un-dilated thresholded response so final crop unclipping measures
    // real text kernel bounds rather than the line-grouping morphology apron.
    cv::threshold(scoreMap, rawBinary, 0.3f, 255.0, cv::THRESH_BINARY);
    rawBinary.convertTo(rawBinary, CV_8UC1);

    cv::Mat binary;
    // Morphology Close - joins horizontally close fragments without bridging adjacent text lines.
    cv::morphologyEx(rawBinary, binary, cv::MORPH_CLOSE, kernelClose);

    // Dilation - Smear horizontally to merge words into single lines while avoiding vertical line merging.
    cv::dilate(binary, binary, kernelDilate);

    return binary;
}

std::vector<std::vector<cv::Point>> TextDetector::findContours(const cv::Mat& binaryResults) {
    std::vector<std::vector<cv::Point>> contours;
    cv::findContours(binaryResults, contours,cv::RETR_EXTERNAL,cv::CHAIN_APPROX_SIMPLE);

    return contours;
}

std::vector<std::vector<cv::Point>> TextDetector::filterContours(
        const std::vector<std::vector<cv::Point>>& contours,
        const cv::Mat& scoreMap,
        const cv::Size& resizedSize)
{

    std::vector<std::vector<cv::Point>> filtered;
    filtered.reserve(contours.size());

    for (const auto& contour : contours) {
        cv::Rect box = cv::boundingRect(contour);

        // Geometry Check
        auto w = static_cast<float>(box.width);
        auto h = static_cast<float>(box.height);
        float aspect = std::max(w, h) / std::max(1.f, std::min(w, h));
        if (aspect > 50.f || std::min(w, h) < 6.f) continue;

        // Boundary Check (reject boxes entirely in padding)
        if (box.x >= resizedSize.width || box.y >= resizedSize.height) continue;

        // Expand slightly (important for game UI text edges)
        const int marginX = 2;
        const int marginY = 5;
        box.x = std::max(0, box.x - marginX);
        box.y = std::max(0, box.y - marginY);
        box.width  = std::min(scoreMap.cols - box.x, box.width  + 2 * marginX);
        box.height = std::min(scoreMap.rows - box.y, box.height + 2 * marginY);

        // ROI views
        cv::Mat scoreROI = scoreMap(box);
        cv::Mat maskROI = cv::Mat::zeros(scoreROI.size(), CV_8UC1);

        // Shift contour into ROI space
        std::vector<cv::Point> shifted;
        shifted.reserve(contour.size());
        for (const auto& p : contour) shifted.emplace_back(p.x - box.x, p.y - box.y);

        std::vector<std::vector<cv::Point>> poly = { shifted };
        cv::fillPoly(maskROI, poly, cv::Scalar(255));

        double maxScore;
        cv::minMaxLoc(scoreROI, nullptr, &maxScore, nullptr, nullptr, maskROI);
        if (maxScore  < 0.5) continue;

        filtered.push_back(contour);
    }

    return filtered;
}

std::vector<cv::Rect> TextDetector::getBoundingBoxes(
        const std::vector<std::vector<cv::Point>>& contours,
        const cv::Mat& rawBinary,
        const cv::Mat& originalRoi,
        const cv::Size& resizedSize,
        const float scaleX,
        const float scaleY)
{

    std::vector<cv::Rect> boundingBoxes;
    boundingBoxes.reserve(contours.size());
    std::vector<cv::Rect> rawBoxes;
    std::vector<cv::Rect> expandedBoxes;
    rawBoxes.reserve(contours.size());
    expandedBoxes.reserve(contours.size());

    const cv::Rect contentBounds(0, 0, resizedSize.width, resizedSize.height);
    for (const auto& contour : contours) {
        // Snap the grouped contour back to the un-dilated score pixels inside its
        // polygon so morphological dilation does not bloat crop height or merge into adjacent rows.
        cv::Rect contourBounds = cv::boundingRect(contour) & contentBounds;
        if (contourBounds.empty()) continue;

        cv::Mat contourMask = cv::Mat::zeros(contourBounds.size(), CV_8UC1);
        std::vector<cv::Point> shifted;
        shifted.reserve(contour.size());
        for (const auto& p : contour) shifted.emplace_back(p.x - contourBounds.x, p.y - contourBounds.y);
        std::vector<std::vector<cv::Point>> poly = { shifted };
        cv::fillPoly(contourMask, poly, cv::Scalar(255));

        cv::Mat maskedRaw;
        cv::bitwise_and(rawBinary(contourBounds), contourMask, maskedRaw);
        std::vector<cv::Point> rawPoints;
        cv::findNonZero(maskedRaw, rawPoints);

        cv::Rect boundingBox = contourBounds;
        if (!rawPoints.empty()) {
            for (auto& pt : rawPoints) {
                pt.x += contourBounds.x;
                pt.y += contourBounds.y;
            }
            for (const auto& linePoints : paddleDbSplitStackedLinePoints(rawPoints)) {
                cv::Rect lineBox = cv::boundingRect(linePoints) & contentBounds;
                if (lineBox.empty()) continue;
                cv::RotatedRect lineDetected = cv::minAreaRect(linePoints);
                rawBoxes.push_back(lineBox);
                // DB detects the interior of a text region. Fixed margins can clip large
                // glyphs (notably T crossbars). Use Paddle's size-dependent unclip distance
                // from the un-dilated kernel's minimum-area rectangle, then clamp to content.
                expandedBoxes.push_back(paddleDbExpandedCrop(lineBox, resizedSize.width, resizedSize.height,
                                                             lineDetected.size.width, lineDetected.size.height));
            }
        } else {
            cv::RotatedRect detectedBox = cv::minAreaRect(contour);
            if (boundingBox.empty()) continue;
            rawBoxes.push_back(boundingBox);
            expandedBoxes.push_back(paddleDbExpandedCrop(boundingBox, resizedSize.width, resizedSize.height,
                                                         detectedBox.size.width, detectedBox.size.height));
        }
    }

    // Preserve recovered glyph height while removing horizontal spill into the
    // next word. Use original detector gaps so reading order and font size do not
    // move the boundary between adjacent text regions.
    for (const auto& boundingBox : paddleDbSeparateNeighborCrops(rawBoxes, expandedBoxes)) {
        // Convert outward (floor left/top, ceil right/bottom) and clamp strictly inside the ROI.
        const PaddleDbRect mapped = paddleDbScaleBoxOutward(
                {boundingBox.x, boundingBox.y, boundingBox.width, boundingBox.height},
                scaleX,
                scaleY,
                originalRoi.cols,
                originalRoi.rows);
        cv::Rect originalBox(mapped.x, mapped.y, mapped.width, mapped.height);

        // Final validation
        if (originalBox.width <= 0 || originalBox.height <= 0) continue;

        boundingBoxes.push_back(originalBox);
    }

    return boundingBoxes;
}

std::vector<TextDetectorResult> TextDetector::formatResults(
        const cv::Mat &originalRoi,
        const std::vector<cv::Rect> &boundingBoxes)
{
    std::vector<TextDetectorResult> results;
    results.reserve(boundingBoxes.size());

    for (const cv::Rect& boundingBox : boundingBoxes) {
        // We don't need to clone, as we keep the crop for the whole matching process
        cv::Mat crop = originalRoi(boundingBox);

        // Rotate vertical crops to horizontal for better recognition compatibility.
        if (crop.rows > crop.cols) {
            cv::rotate(crop, crop, cv::ROTATE_90_CLOCKWISE);
        }

        results.emplace_back(boundingBox, crop);
    }

    return results;
}
