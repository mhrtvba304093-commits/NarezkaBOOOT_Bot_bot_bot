package com.narezkabot.app;

import android.graphics.Bitmap;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.EGLExt;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** Draws decoded source frames and a chroma-keyed banner directly into a MediaCodec surface. */
final class GlFrameRenderer {
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final String VERTEX_SHADER =
            "attribute vec2 aPosition;\n" +
            "attribute vec2 aTexCoord;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() { gl_Position = vec4(aPosition, 0.0, 1.0); vTexCoord = aTexCoord; }";
    private static final String FRAGMENT_SHADER =
            "precision mediump float;\n" +
            "uniform sampler2D uTexture;\n" +
            "uniform vec3 uKeyColor;\n" +
            "uniform float uSimilarity;\n" +
            "uniform float uSoftness;\n" +
            "uniform float uUseKey;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "  vec4 c = texture2D(uTexture, vTexCoord);\n" +
            "  if (uUseKey > 0.5) {\n" +
            "    float d = distance(c.rgb, uKeyColor);\n" +
            "    float a = smoothstep(uSimilarity, uSimilarity + max(uSoftness, 0.001), d);\n" +
            "    float spill = max(0.0, dot(c.rgb, uKeyColor) - dot(uKeyColor, uKeyColor) * 0.72);\n" +
            "    vec3 rgb = clamp(c.rgb - uKeyColor * spill * 0.22, 0.0, 1.0);\n" +
            "    gl_FragColor = vec4(rgb, a * c.a);\n" +
            "  } else { gl_FragColor = c; }\n" +
            "}";

    private final int width;
    private final int height;
    private final float bannerAspect;
    private final EGLDisplay display;
    private final EGLContext context;
    private final EGLSurface windowSurface;
    private final int program;
    private final int sourceTexture;
    private final int bannerTexture;
    private final int textureUniform;
    private final int keyColorUniform;
    private final int similarityUniform;
    private final int softnessUniform;
    private final int useKeyUniform;
    private final int positionAttribute;
    private final int texCoordAttribute;
    private final FloatBuffer positionBuffer = directFloatBuffer(8);
    private final FloatBuffer texCoordBuffer = directFloatBuffer(8);
    private final float[] sourceVertices = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
    private final float[] defaultTexCoords = {0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f};
    private final float[] sourceTexCoords = new float[8];
    private final float[] bannerVertices = new float[8];
    private int sourceTextureWidth;
    private int sourceTextureHeight;
    private int bannerTextureWidth;
    private int bannerTextureHeight;
    private boolean released;

    GlFrameRenderer(Surface encoderSurface, int width, int height, int bannerWidth, int bannerHeight) {
        this.width = width;
        this.height = height;
        this.bannerAspect = bannerHeight > 0 ? (float) bannerWidth / (float) bannerHeight : 0.5625f;

        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (display == EGL14.EGL_NO_DISPLAY) throw new IllegalStateException("Не удалось открыть EGL display");
        int[] version = new int[2];
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) throw new IllegalStateException("Не удалось инициализировать EGL");

        int[] configAttributes = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] configCount = new int[1];
        if (!EGL14.eglChooseConfig(display, configAttributes, 0, configs, 0, 1, configCount, 0) || configCount[0] == 0) {
            throw new IllegalStateException("Не найдена EGL-конфигурация для видеокодера");
        }

        int[] contextAttributes = { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE };
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, contextAttributes, 0);
        if (context == null || context == EGL14.EGL_NO_CONTEXT) throw new IllegalStateException("Не удалось создать EGL context");
        int[] surfaceAttributes = { EGL14.EGL_NONE };
        windowSurface = EGL14.eglCreateWindowSurface(display, configs[0], encoderSurface, surfaceAttributes, 0);
        if (windowSurface == null || windowSurface == EGL14.EGL_NO_SURFACE) throw new IllegalStateException("Не удалось привязать поверхность видеокодера");
        makeCurrent();

        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        sourceTexture = createTexture();
        bannerTexture = createTexture();
        textureUniform = GLES20.glGetUniformLocation(program, "uTexture");
        keyColorUniform = GLES20.glGetUniformLocation(program, "uKeyColor");
        similarityUniform = GLES20.glGetUniformLocation(program, "uSimilarity");
        softnessUniform = GLES20.glGetUniformLocation(program, "uSoftness");
        useKeyUniform = GLES20.glGetUniformLocation(program, "uUseKey");
        positionAttribute = GLES20.glGetAttribLocation(program, "aPosition");
        texCoordAttribute = GLES20.glGetAttribLocation(program, "aTexCoord");
        GLES20.glViewport(0, 0, width, height);
        checkGl("инициализация рендера");
    }

    void render(Bitmap source, Bitmap banner, long presentationTimeNs, ChromakeySettings settings, float outputAspect) {
        if (released) throw new IllegalStateException("Renderer уже закрыт");
        makeCurrent();
        GLES20.glViewport(0, 0, width, height);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        upload(sourceTexture, source, true);
        GLES20.glUseProgram(program);
        setKeyUniforms(settings, false);
        centerCropTexCoords(source, outputAspect, sourceTexCoords);
        drawQuad(sourceTexture, sourceVertices, sourceTexCoords);

        if (banner != null) {
            upload(bannerTexture, banner, false);
            float panelWidth = Math.min(width, height * 1.40f) * ChromakeySettings.clamp(settings.overlayScale, 0.45f, 1f);
            float fullBannerWidth = panelWidth / 0.88f;
            float fullBannerHeight = fullBannerWidth / Math.max(0.1f, bannerAspect);
            float halfWidth = fullBannerWidth / width;
            float halfHeight = fullBannerHeight / height;
            float centerX = (ChromakeySettings.clamp(settings.overlayX, 0f, 1f) - 0.5f) * 2f;
            float centerY = (0.5f - ChromakeySettings.clamp(settings.overlayY, 0f, 1f)) * 2f;
            bannerVertices[0] = centerX - halfWidth;
            bannerVertices[1] = centerY - halfHeight;
            bannerVertices[2] = centerX + halfWidth;
            bannerVertices[3] = centerY - halfHeight;
            bannerVertices[4] = centerX - halfWidth;
            bannerVertices[5] = centerY + halfHeight;
            bannerVertices[6] = centerX + halfWidth;
            bannerVertices[7] = centerY + halfHeight;

            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
            setKeyUniforms(settings, true);
            drawQuad(bannerTexture, bannerVertices);
            GLES20.glDisable(GLES20.GL_BLEND);
        }

        EGLExt.eglPresentationTimeANDROID(display, windowSurface, presentationTimeNs);
        if (!EGL14.eglSwapBuffers(display, windowSurface)) throw new IllegalStateException("EGL не смог передать кадр кодеру");
        checkGl("рендер кадра");
    }

    private void setKeyUniforms(ChromakeySettings settings, boolean enabled) {
        GLES20.glUniform1i(textureUniform, 0);
        GLES20.glUniform3f(keyColorUniform,
                ((settings.keyColor >> 16) & 0xff) / 255f,
                ((settings.keyColor >> 8) & 0xff) / 255f,
                (settings.keyColor & 0xff) / 255f);
        GLES20.glUniform1f(similarityUniform, settings.similarity);
        GLES20.glUniform1f(softnessUniform, settings.softness);
        GLES20.glUniform1f(useKeyUniform, enabled ? 1f : 0f);
    }

    // Reuse GPU texture storage frame-to-frame; reallocate only if a decoded frame changes size.
    private void upload(int texture, Bitmap bitmap, boolean source) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
        int oldWidth = source ? sourceTextureWidth : bannerTextureWidth;
        int oldHeight = source ? sourceTextureHeight : bannerTextureHeight;
        if (oldWidth == bitmap.getWidth() && oldHeight == bitmap.getHeight()) {
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap);
        } else {
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0);
            if (source) {
                sourceTextureWidth = bitmap.getWidth();
                sourceTextureHeight = bitmap.getHeight();
            } else {
                bannerTextureWidth = bitmap.getWidth();
                bannerTextureHeight = bitmap.getHeight();
            }
        }
    }

    private static void centerCropTexCoords(Bitmap bitmap, float targetAspect, float[] coords) {
        float sourceAspect = bitmap.getWidth() / (float) Math.max(1, bitmap.getHeight());
        float left = 0f, right = 1f, top = 0f, bottom = 1f;
        if (targetAspect > 0f && sourceAspect > targetAspect) {
            float visible = targetAspect / sourceAspect;
            left = (1f - visible) * 0.5f;
            right = 1f - left;
        } else if (targetAspect > 0f && sourceAspect < targetAspect) {
            float visible = sourceAspect / targetAspect;
            top = (1f - visible) * 0.5f;
            bottom = 1f - top;
        }
        coords[0] = left;
        coords[1] = bottom;
        coords[2] = right;
        coords[3] = bottom;
        coords[4] = left;
        coords[5] = top;
        coords[6] = right;
        coords[7] = top;
    }

    private void drawQuad(int texture, float[] positions) {
        drawQuad(texture, positions, defaultTexCoords);
    }

    private void drawQuad(int texture, float[] positions, float[] texCoords) {
        positionBuffer.clear();
        positionBuffer.put(positions);
        positionBuffer.position(0);
        texCoordBuffer.clear();
        texCoordBuffer.put(texCoords);
        texCoordBuffer.position(0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
        GLES20.glEnableVertexAttribArray(positionAttribute);
        GLES20.glEnableVertexAttribArray(texCoordAttribute);
        GLES20.glVertexAttribPointer(positionAttribute, 2, GLES20.GL_FLOAT, false, 0, positionBuffer);
        GLES20.glVertexAttribPointer(texCoordAttribute, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(positionAttribute);
        GLES20.glDisableVertexAttribArray(texCoordAttribute);
    }

    private static FloatBuffer directFloatBuffer(int floatCount) {
        return ByteBuffer.allocateDirect(floatCount * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    private int createTexture() {
        int[] texture = new int[1];
        GLES20.glGenTextures(1, texture, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture[0]);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        return texture[0];
    }

    private static int createProgram(String vertexSource, String fragmentSource) {
        int vertex = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource);
        int fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource);
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vertex);
        GLES20.glAttachShader(program, fragment);
        GLES20.glLinkProgram(program);
        int[] status = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0);
        if (status[0] == 0) {
            String message = GLES20.glGetProgramInfoLog(program);
            GLES20.glDeleteProgram(program);
            throw new IllegalStateException("Не удалось собрать chromakey shader: " + message);
        }
        GLES20.glDeleteShader(vertex);
        GLES20.glDeleteShader(fragment);
        return program;
    }

    private static int compileShader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] status = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
        if (status[0] == 0) {
            String message = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new IllegalStateException("Ошибка GLSL: " + message);
        }
        return shader;
    }

    private void makeCurrent() {
        if (!EGL14.eglMakeCurrent(display, windowSurface, windowSurface, context)) {
            throw new IllegalStateException("Не удалось активировать EGL context");
        }
    }

    private static void checkGl(String phase) {
        int error = GLES20.glGetError();
        if (error != GLES20.GL_NO_ERROR) throw new IllegalStateException("OpenGL ошибка " + error + " («" + phase + "»)");
    }

    void release() {
        if (released) return;
        released = true;
        try {
            makeCurrent();
            GLES20.glDeleteTextures(2, new int[]{sourceTexture, bannerTexture}, 0);
            GLES20.glDeleteProgram(program);
        } catch (Exception ignored) { }
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        EGL14.eglDestroySurface(display, windowSurface);
        EGL14.eglDestroyContext(display, context);
        EGL14.eglTerminate(display);
    }
}
