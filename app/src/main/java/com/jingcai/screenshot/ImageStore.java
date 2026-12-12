package com.jingcai.screenshot;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Size;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

final class ImageStore {
    private static final Uri COLLECTION = MediaStore.Images.Media.getContentUri(
            MediaStore.VOLUME_EXTERNAL_PRIMARY);
    private static final String PATH = Environment.DIRECTORY_PICTURES + "/净裁/";
    private static final String ID = MediaStore.Images.Media._ID;
    private static final String NAME = MediaStore.Images.Media.DISPLAY_NAME;
    private static final String WIDTH = MediaStore.Images.Media.WIDTH;
    private static final String HEIGHT = MediaStore.Images.Media.HEIGHT;
    private static final String LOCATION = MediaStore.Images.Media.RELATIVE_PATH;
    private static final String PENDING = MediaStore.Images.Media.IS_PENDING;
    private static final String ADDED = MediaStore.Images.Media.DATE_ADDED;
    private static final String PREFIX = "净裁_";
    private static final String FLOATING_PREFIX = PREFIX + "悬浮_";
    private static final int DETECTION_SIZE = 2560;

    record Review(Bitmap bitmap, Size size, Rect crop, boolean suggested) {}
    record Result(Uri uri, int width, int height) {}
    record Capture(Result output, boolean suggested) {}
    record Photo(Uri uri, String name, String album) {}
    private record SavedFile(String name, long date, Result result) {}

    private final ContentResolver resolver;

    ImageStore(ContentResolver resolver) {
        this.resolver = resolver;
    }

    List<Photo> photos() {
        List<Photo> photos = new ArrayList<>();
        Uri collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL);
        String bucket = MediaStore.Images.Media.BUCKET_DISPLAY_NAME;
        String volume = MediaStore.Images.Media.VOLUME_NAME;
        try (Cursor cursor = resolver.query(collection, new String[]{ID, NAME, bucket, volume},
                PENDING + " = 0", null, ADDED + " DESC, " + ID + " DESC")) {
            while (cursor != null && cursor.moveToNext()) {
                String album = cursor.getString(2);
                String sourceVolume = cursor.getString(3);
                Uri source = sourceVolume == null ? collection : MediaStore.Images.Media.getContentUri(sourceVolume);
                photos.add(new Photo(ContentUris.withAppendedId(source, cursor.getLong(0)),
                        cursor.getString(1), album == null || album.trim().isEmpty() ? "其他图片" : album));
            }
        }
        return photos;
    }

    Review review(Uri uri, boolean detect) throws IOException {
        return review(uri, detect, null);
    }

    Review review(Uri uri, boolean detect, Rect region) throws IOException {
        Size[] original = new Size[1];
        int limit = detect ? DETECTION_SIZE : 1920;
        Bitmap bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri),
                (decoder, info, source) -> {
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    original[0] = info.getSize();
                    if (region == null) {
                        resizeToFit(decoder, original[0], limit);
                    } else {
                        configureRegion(decoder, original[0], region, limit);
                    }
                });
        Rect area = region == null
                ? new Rect(0, 0, original[0].getWidth(), original[0].getHeight()) : region;
        Rect crop = new Rect(area);
        boolean suggested = false;
        if (detect) {
            int sampleWidth = bitmap.getWidth();
            int sampleHeight = bitmap.getHeight();
            CropDetector.Bounds bounds = detect(bitmap, region != null);
            crop.set(area.left + scale(bounds.left(), sampleWidth, area.width()),
                    area.top + scale(bounds.top(), sampleHeight, area.height()),
                    area.left + scale(bounds.right(), sampleWidth, area.width()),
                    area.top + scale(bounds.bottom(), sampleHeight, area.height()));
            suggested = bounds.suggested();
        }
        return new Review(bitmap, original[0], crop, suggested);
    }

    private static CropDetector.Bounds detect(Bitmap bitmap, boolean local) {
        int width = bitmap.getWidth(), height = bitmap.getHeight();
        int[] pixels = new int[width * height];
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
        return local ? CropDetector.detectLocal(pixels, width, height)
                : CropDetector.detect(pixels, width, height);
    }

    private static void configureRegion(ImageDecoder decoder, Size image, Rect region, int limit) {
        int width = image.getWidth();
        int height = image.getHeight();
        if (region.isEmpty() || !new Rect(0, 0, width, height).contains(region)) {
            throw new IllegalArgumentException("Image changed after the region was selected");
        }
        double scale = Math.min((double) limit / Math.max(region.width(), region.height()),
                Math.sqrt(16_000_000.0 / ((double) width * height)));
        if (scale >= 1) {
            decoder.setCrop(region);
            return;
        }
        int sampleWidth = Math.max(1, (int) Math.round(width * scale));
        int sampleHeight = Math.max(1, (int) Math.round(height * scale));
        decoder.setTargetSize(sampleWidth, sampleHeight);
        int left = Math.min(sampleWidth - 1, scale(region.left, width, sampleWidth));
        int top = Math.min(sampleHeight - 1, scale(region.top, height, sampleHeight));
        decoder.setCrop(new Rect(left, top, Math.max(left + 1, scale(region.right, width, sampleWidth)),
                Math.max(top + 1, scale(region.bottom, height, sampleHeight))));
    }

    Bitmap preview(Uri uri) throws IOException {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri),
                (decoder, info, source) -> resizeToFit(decoder, info.getSize(), 1920));
    }

    private static int scale(int value, int from, int to) {
        return (int) Math.round((double) value * to / from);
    }

    private static void resizeToFit(ImageDecoder decoder, Size size, int limit) {
        int maxSide = Math.max(size.getWidth(), size.getHeight());
        if (maxSide > limit) {
            decoder.setTargetSize(Math.max(1, scale(size.getWidth(), maxSide, limit)),
                    Math.max(1, scale(size.getHeight(), maxSide, limit)));
        }
    }

    Uri save(Uri input, Rect crop, String filename, SaveFolders.Folder folder) throws IOException {
        synchronized (ImageStore.class) {
            Uri tree = folder.tree();
            Uri existing = tree == null ? find(filename) : findDocument(tree, filename);
            if (existing != null) return existing;
            Bitmap bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, input),
                    (decoder, info, source) -> {
                        decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                        decoder.setCrop(crop);
                    });
            try {
                return tree == null ? publishCrop(bitmap, filename) : publishDocument(bitmap, tree, filename);
            } finally {
                bitmap.recycle();
            }
        }
    }

    Capture saveCapture(Bitmap screen, String captureId, SaveFolders.Folder folder,
                        BooleanSupplier cancelled) throws IOException {
        if (cancelled.getAsBoolean()) return null;
        int width = screen.getWidth(), height = screen.getHeight();
        int longSide = Math.max(width, height);
        Bitmap sample = longSide <= DETECTION_SIZE ? screen : Bitmap.createScaledBitmap(screen,
                Math.max(1, scale(width, longSide, DETECTION_SIZE)),
                Math.max(1, scale(height, longSide, DETECTION_SIZE)), true);
        Bitmap result = screen;
        try {
            CropDetector.Bounds bounds = detect(sample, false);
            if (cancelled.getAsBoolean()) return null;
            if (bounds.suggested()) {
                int left = scale(bounds.left(), sample.getWidth(), width);
                int top = scale(bounds.top(), sample.getHeight(), height);
                int right = scale(bounds.right(), sample.getWidth(), width);
                int bottom = scale(bounds.bottom(), sample.getHeight(), height);
                result = Bitmap.createBitmap(screen, left, top, right - left, bottom - top);
            }
            String filename = FLOATING_PREFIX + captureId + ".png";
            synchronized (ImageStore.class) {
                if (cancelled.getAsBoolean()) return null;
                Uri uri = folder.tree() == null ? publishCrop(result, filename)
                        : publishDocument(result, folder.tree(), filename);
                return new Capture(new Result(uri, result.getWidth(), result.getHeight()), bounds.suggested());
            }
        } finally {
            if (result != screen) result.recycle();
            if (sample != screen) sample.recycle();
        }
    }

    boolean deleteCapture(Result result) throws IOException {
        Uri uri = result.uri();
        boolean document = DocumentsContract.isTreeUri(uri);
        try {
            if (document ? DocumentsContract.deleteDocument(resolver, uri)
                    : resolver.delete(uri, null, null) != 0) return true;
        } catch (FileNotFoundException ex) {
            return true;
        }
        String idColumn = document ? Document.COLUMN_DOCUMENT_ID : ID;
        try (Cursor cursor = resolver.query(uri, new String[]{idColumn}, null, null, null)) {
            return cursor != null && !cursor.moveToFirst();
        }
    }

    private Uri publishCrop(Bitmap bitmap, String filename) throws IOException {
        Uri uri = null;
        boolean published = false;
        try {
            ContentValues metadata = new ContentValues();
            metadata.put(NAME, filename);
            metadata.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
            metadata.put(LOCATION, PATH);
            metadata.put(WIDTH, bitmap.getWidth());
            metadata.put(HEIGHT, bitmap.getHeight());
            metadata.put(PENDING, 1);
            uri = resolver.insert(COLLECTION, metadata);
            if (uri == null) {
                throw new IOException("Could not create output");
            }
            writePng(bitmap, uri);
            ContentValues update = new ContentValues();
            update.put(PENDING, 0);
            if (resolver.update(uri, update, null, null) != 1) {
                throw new IOException("Could not publish output");
            }
            published = true;
            return uri;
        } finally {
            if (!published && uri != null) {
                try {
                    resolver.delete(uri, null, null);
                } catch (RuntimeException ignored) {
                    // An unpublished row remains hidden from the gallery.
                }
            }
        }
    }

    private Uri publishDocument(Bitmap bitmap, Uri tree, String filename) throws IOException {
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        String pendingName = "." + filename + ".pending.png";
        deleteDocument(findDocument(tree, pendingName));
        Uri staging = DocumentsContract.createDocument(resolver, parent, "image/png", pendingName);
        if (staging == null) throw new IOException("Could not create document in folder");
        try {
            writePng(bitmap, staging);
            try {
                Uri finished = DocumentsContract.renameDocument(resolver, staging, filename);
                if (finished != null) {
                    staging = null;
                    return finished;
                }
            } catch (UnsupportedOperationException | FileNotFoundException ignored) {
                // Some providers implement create and write without rename.
            }
            Uri finished = DocumentsContract.createDocument(resolver, parent, "image/png", filename);
            if (finished == null) throw new IOException("Could not create final document");
            try {
                writePng(bitmap, finished);
                return finished;
            } catch (IOException | RuntimeException ex) {
                deleteDocument(finished);
                throw ex;
            }
        } finally {
            deleteDocument(staging);
        }
    }

    private void writePng(Bitmap bitmap, Uri uri) throws IOException {
        ParcelFileDescriptor output = resolver.openFileDescriptor(uri, "w");
        if (output == null) throw new IOException("Could not open output");
        try (ParcelFileDescriptor.AutoCloseOutputStream stream =
                     new ParcelFileDescriptor.AutoCloseOutputStream(output)) {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                throw new IOException("Could not write PNG");
            }
            stream.flush();
            if (output.getStatSize() >= 0) stream.getFD().sync();
        }
    }

    private void deleteDocument(Uri uri) {
        if (uri == null) return;
        try {
            DocumentsContract.deleteDocument(resolver, uri);
        } catch (Exception ex) {
            Log.w("CleanCrop", "Could not remove incomplete output", ex);
        }
    }

    private Cursor listDocuments(Uri tree, String... columns) {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        return resolver.query(children, columns, null, null, null);
    }

    private Uri findDocument(Uri tree, String filename) {
        try (Cursor cursor = listDocuments(tree, Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME)) {
            while (cursor != null && cursor.moveToNext()) {
                if (filename.equals(cursor.getString(1))) {
                    return DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0));
                }
            }
        }
        return null;
    }

    private Uri find(String filename) {
        try (Cursor cursor = resolver.query(COLLECTION, new String[]{ID},
                LOCATION + " = ? AND " + PENDING + " = 0 AND " + NAME + " = ?",
                new String[]{PATH, filename}, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                return ContentUris.withAppendedId(COLLECTION, cursor.getLong(0));
            }
            return null;
        }
    }

    List<Result> results(List<SaveFolders.Folder> folders) {
        return results(folders, false);
    }

    List<Result> floatingResults(List<SaveFolders.Folder> folders) {
        return results(folders, true);
    }

    private List<Result> results(List<SaveFolders.Folder> folders, boolean floatingOnly) {
        List<SavedFile> rows = new ArrayList<>();
        Set<String> names = new HashSet<>();
        String prefix = floatingOnly ? FLOATING_PREFIX : PREFIX;
        try (Cursor cursor = resolver.query(COLLECTION, new String[]{ID, WIDTH, HEIGHT, NAME, ADDED},
                LOCATION + " = ? AND " + PENDING + " = 0", new String[]{PATH}, null)) {
            while (cursor != null && cursor.moveToNext()) {
                String name = cursor.getString(3);
                if (!outputName(name, prefix) || !names.add(name)) continue;
                rows.add(new SavedFile(name, cursor.getLong(4) * 1000,
                        new Result(ContentUris.withAppendedId(COLLECTION, cursor.getLong(0)),
                                cursor.getInt(1), cursor.getInt(2))));
            }
        }
        for (SaveFolders.Folder folder : folders) {
            Uri tree = folder.tree();
            if (tree == null) continue;
            try (Cursor cursor = listDocuments(tree, Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
                    Document.COLUMN_LAST_MODIFIED)) {
                while (cursor != null && cursor.moveToNext()) {
                    String name = cursor.getString(1);
                    if (!outputName(name, prefix) || !names.add(name)) continue;
                    Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0));
                    rows.add(new SavedFile(name, cursor.getLong(2), new Result(uri, 0, 0)));
                }
            } catch (RuntimeException ex) {
                Log.w("CleanCrop", "Could not list outputs in a preset folder", ex);
            }
        }
        rows.sort((floatingOnly ? Comparator.comparing(SavedFile::name)
                : Comparator.comparingLong(SavedFile::date).thenComparing(SavedFile::name)).reversed());
        List<Result> results = new ArrayList<>(rows.size());
        for (SavedFile row : rows) results.add(row.result());
        return results;
    }

    private static boolean outputName(String name, String prefix) {
        return name != null && name.startsWith(prefix) && name.endsWith(".png");
    }

    Bitmap thumbnail(Uri uri, int size) throws IOException {
        try {
            return resolver.loadThumbnail(uri, new Size(size, size), null);
        } catch (IOException | UnsupportedOperationException ex) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri),
                    (decoder, info, source) -> resizeToFit(decoder, info.getSize(), size));
        }
    }
}
