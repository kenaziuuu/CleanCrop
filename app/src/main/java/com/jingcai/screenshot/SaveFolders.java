package com.jingcai.screenshot;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.util.ArrayList;
import java.util.List;

final class SaveFolders {
    record Folder(Uri tree, String label) {}
    static final Folder ALBUM = new Folder(null, "相册 › 净裁");

    private final SharedPreferences preferences;

    SaveFolders(Context context) {
        preferences = context.getSharedPreferences("save_folders", Context.MODE_PRIVATE);
    }

    Folder defaultFolder() {
        return folder(preferences.getString("default", null));
    }

    Folder folder(String value) {
        if (value == null || value.isEmpty()) return ALBUM;
        Uri uri = Uri.parse(value);
        return new Folder(uri, preferences.getString("label:" + value, describe(uri)));
    }

    List<Folder> choices() {
        List<Folder> folders = new ArrayList<>();
        folders.add(ALBUM);
        for (String key : preferences.getAll().keySet()) {
            if (key.startsWith("label:")) folders.add(folder(key.substring(6)));
        }
        folders.subList(1, folders.size()).sort(java.util.Comparator.comparing(Folder::label));
        return folders;
    }

    Folder remember(Uri tree) {
        String label = describe(tree);
        preferences.edit().putString("label:" + tree, label).apply();
        return new Folder(tree, label);
    }

    void setDefault(Folder folder) {
        preferences.edit().putString("default", key(folder)).apply();
    }

    static String key(Folder folder) {
        return folder.tree() == null ? null : folder.tree().toString();
    }

    private static String describe(Uri tree) {
        String id = DocumentsContract.getTreeDocumentId(tree);
        if ("com.android.externalstorage.documents".equals(tree.getAuthority())) {
            if (id.startsWith("primary:")) return "内部存储 › " + id.substring(8);
            return id.replace(":", " › ");
        }
        return id;
    }
}
