package com.jingcai.screenshot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

final class CropDetector {
    record Bounds(int left, int top, int right, int bottom, boolean suggested) {}
    private record Span(int start, int end) {}
    private record Edge(int position, double score) {}

    private CropDetector() {}

    static Bounds detect(int[] pixels, int width, int height) {
        Profile rows = new Profile(pixels, width, height, true, 0, width);
        Span vertical = rows.select(Math.max(height / 6, width / 3));
        Profile columns = new Profile(pixels, width, height, false, vertical.start, vertical.end);
        Span horizontal = columns.select(width / 2);

        // An image viewer can leave a one-pixel frame or a resampled color fringe.
        // Only consider these narrow edges when the opposite axis identified a frame.
        if (vertical.start > 0 || vertical.end < height) {
            horizontal = columns.removeFringe(horizontal);
        }
        if (horizontal.start > 0 || horizontal.end < width) {
            Profile innerRows = new Profile(pixels, width, height, true, horizontal.start, horizontal.end);
            vertical = innerRows.removeFringe(vertical);
        }
        return new Bounds(horizontal.start, vertical.start, horizontal.end, vertical.end,
                horizontal.start > 0 || vertical.start > 0
                        || horizontal.end < width || vertical.end < height);
    }

    static Bounds detectLocal(int[] pixels, int width, int height) {
        // The user has identified the subject. Only peel away flat padding with a clear edge.
        int left = matteInset(pixels, 0, 1, width, height, width);
        int right = width - matteInset(pixels, width - 1, -1, width - left, height, width);
        int top = horizontalMatteInset(pixels, left, width, height, right - left);
        int bottom = height - horizontalMatteInset(pixels, (height - 1) * width + left,
                -width, height - top, right - left);
        if (top > 0 || bottom < height) {
            int offset = top * width;
            if (left == 0) left = matteInset(pixels, offset, 1, right, bottom - top, width);
            if (right == width) right -= matteInset(pixels, offset + width - 1, -1,
                    width - left, bottom - top, width);
        }
        return new Bounds(left, top, right, bottom, left > 0 || top > 0 || right < width || bottom < height);
    }

    private static int horizontalMatteInset(int[] pixels, int origin, int step, int depth, int span) {
        // A screenshot may start above a white sheet and include its gray drag handle.
        // Look for a sustained white strip followed by a strong edge across the image.
        if (depth >= 16 && span >= 16) {
            int samples = Math.min(192, span);
            int leadingLimit = Math.min(96, depth / 6);
            int scanLimit = Math.min(depth - 8, depth / 2);
            int minimumBand = Math.max(6, depth / 60);
            int length = 0;
            for (int line = 0; line <= scanLimit; line++) {
                if (length == 0 && line > leadingLimit) break;
                int start = origin + line * step;
                int light = 0;
                for (int i = 0; i < samples; i++) {
                    if (lightMatte(pixels[start + i * (span - 1) / (samples - 1)])) light++;
                }
                if (light * 100 >= samples * 70) {
                    length++;
                    continue;
                }
                if (length >= minimumBand) {
                    int strong = 0;
                    for (int i = 0; i < samples; i++) {
                        int at = start + i * (span - 1) / (samples - 1);
                        int before = pixels[at - step];
                        if (lightMatte(before) && matteDistance(before, pixels[at]) >= 55
                                && matteDistance(before, pixels[at + step]) >= 55) strong++;
                    }
                    if (strong * 100 >= samples * 60) return line;
                }
                length = 0;
            }
        }
        return matteInset(pixels, origin, step, depth, span, 1);
    }

    private static boolean lightMatte(int pixel) {
        int red = pixel >>> 16 & 255, green = pixel >>> 8 & 255, blue = pixel & 255;
        int low = Math.min(red, Math.min(green, blue));
        return pixel >>> 24 >= 240 && low >= 235 && Math.max(red, Math.max(green, blue)) - low <= 18;
    }

    private static int matteInset(int[] pixels, int origin, int step, int depth, int span, int across) {
        if (depth < 8 || span < 8) return 0;
        int samples = Math.min(192, span);
        int[] offsets = new int[samples];
        for (int i = 0; i < samples; i++) offsets[i] = i * (span - 1) / (samples - 1) * across;
        Integer reference = null;
        for (int candidate : new int[]{samples / 2, samples / 5, samples * 4 / 5}) {
            int color = pixels[origin + offsets[candidate]];
            int matching = 0;
            for (int offset : offsets) {
                if (matteDistance(color, pixels[origin + offset]) <= 15) matching++;
            }
            if (matching * 100 >= samples * 88) {
                reference = color;
                break;
            }
        }
        if (reference == null) return 0;

        int minimum = Math.max(4, (samples * 14 + 99) / 100);
        int limit = Math.min(depth - 8, depth * 4 / 5);
        for (int line = 1; line <= limit; line++) {
            int at = origin + line * step;
            int changed = 0;
            int edge = 0;
            for (int offset : offsets) {
                int sample = pixels[at + offset];
                if (matteDistance(reference, sample) < 24) continue;
                changed++;
                int before = pixels[at + offset - step];
                int after = pixels[at + offset + step];
                if (matteDistance(reference, before) <= 20 && matteDistance(before, sample) >= 26
                        && matteDistance(reference, after) >= 24) {
                    edge++;
                }
            }
            if (changed >= minimum) return edge >= minimum ? line : 0;
        }
        return 0;
    }

    private static int matteDistance(int a, int b) {
        int alpha = Math.abs((a >>> 24) - (b >>> 24));
        if ((a >>> 24) == 0 && (b >>> 24) == 0) return 0;
        return Math.max(alpha, colorDistance(a, b));
    }

    private static int colorDistance(int a, int b) {
        int r = Math.abs(((a >>> 16) & 255) - ((b >>> 16) & 255));
        int g = Math.abs(((a >>> 8) & 255) - ((b >>> 8) & 255));
        int blue = Math.abs((a & 255) - (b & 255));
        return Math.max(r, Math.max(g, blue));
    }

    private static final class Profile {
        private final int length;
        private final int interval;
        private final double[] textureSum;
        private final int[] jumps;
        private final int[] broadJumps;

        Profile(int[] pixels, int width, int height, boolean rows, int crossStart, int crossEnd) {
            length = rows ? height : width;
            interval = Math.max(3, length / 32);
            textureSum = new double[length + 1];
            jumps = new int[length];
            broadJumps = new int[length];

            int margin = (crossEnd - crossStart) / 18;
            int start = crossStart + margin;
            int end = crossEnd - margin;
            int samples = Math.min(192, end - start);
            int[] previous = new int[samples];
            int[] histogram = new int[256];
            int[] lightness = new int[32];

            for (int line = 0; line < length; line++) {
                Arrays.fill(histogram, 0);
                Arrays.fill(lightness, 0);
                int texture = 0;
                int last = 0;
                for (int point = 0; point < samples; point++) {
                    int cross = start + (point * (end - start)) / samples;
                    int pixel = rows ? pixels[line * width + cross] : pixels[cross * width + line];
                    if (point != 0) {
                        texture += Math.min(colorDistance(pixel, last), 36);
                    }
                    if (line != 0) {
                        histogram[colorDistance(pixel, previous[point])]++;
                    }
                    last = pixel;
                    previous[point] = pixel;
                    lightness[lightnessBin(pixel)]++;
                }
                if (line != 0) {
                    jumps[line] = quantile(histogram, (samples + 1) / 2);
                    broadJumps[line] = quantile(histogram, (samples + 3) / 4);
                }
                int medianLightness = quantile(lightness, (samples + 1) / 2);
                int representative = previous[samples / 2];
                for (int pixel : previous) {
                    if (lightnessBin(pixel) == medianLightness) {
                        representative = pixel;
                        break;
                    }
                }
                Arrays.fill(histogram, 0);
                for (int pixel : previous) {
                    histogram[colorDistance(pixel, representative)]++;
                }
                // Broad color variation distinguishes smooth photos from sparse text over a toolbar.
                double spread = Math.min(45, quantile(histogram, (samples * 3 + 4) / 5));
                textureSum[line + 1] = textureSum[line]
                        + 0.60 * texture / Math.max(1, samples - 1) + 0.45 * spread;
            }
        }

        private static int lightnessBin(int pixel) {
            int r = (pixel >>> 16) & 255;
            int g = (pixel >>> 8) & 255;
            int b = pixel & 255;
            return (3 * r + 6 * g + b) / 80;
        }

        private static int quantile(int[] histogram, int minimumVotes) {
            int votes = 0;
            for (int i = 0; i < histogram.length; i++) {
                votes += histogram[i];
                if (votes >= minimumVotes) {
                    return i;
                }
            }
            return histogram.length - 1;
        }

        Span select(int requestedMinimum) {
            int minimum = Math.min(length, Math.max(8, requestedMinimum));
            List<Edge> starts = candidates(true);
            List<Edge> ends = candidates(false);
            Span best = new Span(0, length);
            double bestScore = 0;
            for (Edge start : starts) {
                for (Edge end : ends) {
                    int size = end.position - start.position;
                    if (size < minimum) {
                        continue;
                    }
                    double center = (start.position + end.position) / (2.0 * length);
                    double score = start.score + end.score
                            - 1.2 * Math.abs(center - 0.5)
                            - 0.65 * (1.0 - (double) size / length);
                    if (score > bestScore) {
                        best = new Span(start.position, end.position);
                        bestScore = score;
                    }
                }
            }
            return best;
        }

        private List<Edge> candidates(boolean starts) {
            List<Edge> edges = new ArrayList<>();
            for (int at = 2; at < length - 1; at++) {
                int jump = jumps[at];
                if (jump < 8 || jump < jumps[at - 1] || jump < jumps[at + 1]) {
                    continue;
                }
                double before = mean(at - interval, at - 1);
                double after = mean(at + 1, at + interval + 1);
                double inside = starts ? after : before;
                double outside = starts ? before : after;
                if (inside < outside * 1.45 + 0.75) {
                    continue;
                }
                double contrast = (inside - outside) / (inside + outside + 3);
                int nearby = Math.max(3, interval / 5);
                double nearBefore = mean(at - nearby, at - 1);
                double nearAfter = mean(at + 1, at + nearby + 1);
                double nearContrast = (starts ? nearAfter - nearBefore : nearBefore - nearAfter)
                        / (nearAfter + nearBefore + 3);
                double score = Math.min(1.65, jump / 35.0)
                        + Math.min(1.05, broadJumps[at] / 24.0)
                        + 2.1 * contrast + 0.8 * nearContrast - 1.15;
                if (score > 0.20) {
                    edges.add(new Edge(at, score));
                }
            }
            edges.sort(Comparator.comparingDouble(Edge::score).reversed());
            List<Edge> result = new ArrayList<>();
            result.add(new Edge(starts ? 0 : length, 0));
            for (Edge edge : edges) {
                boolean nearby = result.stream()
                        .anyMatch(other -> Math.abs(other.position - edge.position) < 4 && other.score > 0);
                if (!nearby) {
                    result.add(edge);
                }
                if (result.size() == 13) {
                    break;
                }
            }
            return result;
        }

        private double mean(int start, int end) {
            int from = Math.max(0, start);
            int to = Math.min(length, end);
            return (textureSum[to] - textureSum[from]) / Math.max(1, to - from);
        }

        Span removeFringe(Span span) {
            int limit = Math.min(10, Math.max(2, length / 100));
            int start = span.start;
            int end = span.end;
            if (start == 0) {
                int edge = strongest(1, limit + 1);
                if (edge > 0) {
                    while (edge < limit && jumps[edge + 1] >= 25) {
                        edge++;
                    }
                    start = edge;
                }
            }
            if (end == length) {
                int edge = strongest(length - limit, length);
                if (edge > 0) {
                    while (edge > length - limit && jumps[edge - 1] >= 25) {
                        edge--;
                    }
                    end = edge;
                }
            }
            return end - start >= Math.min(8, length) ? new Span(start, end) : span;
        }

        private int strongest(int start, int end) {
            int best = -1;
            int strength = 35;
            for (int at = Math.max(1, start); at < Math.min(length, end); at++) {
                if (jumps[at] > strength) {
                    best = at;
                    strength = jumps[at];
                }
            }
            return best;
        }
    }
}
