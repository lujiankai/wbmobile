package com.ljk.wbmobile;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.os.Handler;
import android.os.Looper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;

/** 仅处理用户同意压缩的聊天图片。解码前先限尺寸，原图不改写。 */
final class ChatPhoto {
    private static final int MAX_EDGE = 2048;

    static void compress(MethodCall call, MethodChannel.Result result) {
        byte[] bytes = call.argument("bytes");
        Integer maxBytes = call.argument("maxBytes");
        if (bytes == null || bytes.length > Attachments.FILE_LIMIT
                || maxBytes == null || maxBytes < 65536 || maxBytes > GatewayRequest.BODY_LIMIT) {
            result.error("PHOTO_LIMIT", "本条消息的图片空间不足，请分开发送", null);
            return;
        }
        Handler ui = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            try {
                byte[] jpeg = resize(bytes, maxBytes);
                ui.post(() -> result.success(jpeg));
            } catch (Exception | OutOfMemoryError ignored) {
                ui.post(() -> result.error("PHOTO_SIZE", "图片压缩失败，请按文件添加或分开发送", null));
            }
        }, "wb-photo").start();
    }

    private static byte[] resize(byte[] bytes, int budget) throws IOException {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        if (opts.outWidth <= 0 || opts.outHeight <= 0) throw new IOException();
        int edge = Math.max(opts.outWidth, opts.outHeight);
        opts.inSampleSize = 1;
        while (edge / opts.inSampleSize > MAX_EDGE) opts.inSampleSize *= 2;
        opts.inJustDecodeBounds = false;
        Bitmap image = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        if (image == null) throw new IOException();
        try {
            int orientation = ExifInterface.ORIENTATION_NORMAL;
            try {
                ExifInterface exif = new ExifInterface(new ByteArrayInputStream(bytes));
                orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, orientation);
            } catch (IOException ignored) { /* 图片可能没有 EXIF。 */ }
            Matrix matrix = new Matrix();
            switch (orientation) {
                case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: matrix.setScale(-1, 1); break;
                case ExifInterface.ORIENTATION_FLIP_VERTICAL: matrix.setScale(1, -1); break;
                case ExifInterface.ORIENTATION_ROTATE_90: matrix.setRotate(90); break;
                case ExifInterface.ORIENTATION_ROTATE_180: matrix.setRotate(180); break;
                case ExifInterface.ORIENTATION_ROTATE_270: matrix.setRotate(270); break;
                case ExifInterface.ORIENTATION_TRANSPOSE:
                    matrix.setRotate(90); matrix.postScale(-1, 1); break;
                case ExifInterface.ORIENTATION_TRANSVERSE:
                    matrix.setRotate(270); matrix.postScale(-1, 1); break;
                default: break;
            }
            if (!matrix.isIdentity()) {
                Bitmap rotated = Bitmap.createBitmap(image, 0, 0, image.getWidth(),
                        image.getHeight(), matrix, true);
                if (rotated != image) image.recycle();
                image = rotated;
            }
            if (image.hasAlpha()) {
                Bitmap white = Bitmap.createBitmap(image.getWidth(), image.getHeight(),
                        Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(white);
                canvas.drawColor(Color.WHITE);
                canvas.drawBitmap(image, 0, 0, null);
                image.recycle();
                image = white;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (int pass = 0; pass < 5; pass++) {
                out.reset();
                if (!image.compress(Bitmap.CompressFormat.JPEG, pass == 0 ? 88 : 76, out)) {
                    throw new IOException();
                }
                if (out.size() <= budget) return out.toByteArray();
                int w = Math.max(1, image.getWidth() * 2 / 3);
                int h = Math.max(1, image.getHeight() * 2 / 3);
                Bitmap smaller = Bitmap.createScaledBitmap(image, w, h, true);
                if (smaller != image) image.recycle();
                image = smaller;
            }
            throw new IOException();
        } finally {
            image.recycle();
        }
    }
}
