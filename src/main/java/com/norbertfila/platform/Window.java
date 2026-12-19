package com.norbertfila.platform;

import static org.lwjgl.glfw.GLFW.*;

import org.lwjgl.glfw.GLFWErrorCallback;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GLUtil;
import org.lwjgl.system.Callback;

public final class Window implements AutoCloseable {
    private final GLFWErrorCallback errorCallback;
    private final boolean visible;
    private long handle;
    private boolean glfwInitialized;
    private boolean glCapabilitiesCreated;
    private Callback debugCallback;
    private boolean closed;

    public Window(int width, int height, String title) {
        this(width, height, title, true);
    }

    /** Hidden windows keep a real OpenGL context without taking focus or capturing input. */
    public Window(int width, int height, String title, boolean visible) {
        this.visible = visible;
        GLFWErrorCallback callback = GLFWErrorCallback.createPrint(System.err).set();
        if (!glfwInit()) {
            callback.free();
            throw new IllegalStateException("GLFW init failed");
        }
        errorCallback = callback;
        glfwInitialized = true;
        try {
            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 4);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 6);
            glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            handle = glfwCreateWindow(width, height, title, 0, 0);
            if (handle == 0) {
                throw new IllegalStateException("Window creation failed (requires OpenGL 4.6)");
            }
            glfwMakeContextCurrent(handle);
            GL.createCapabilities();
            glCapabilitiesCreated = true;
            if (Boolean.getBoolean("voxel.glDebug")) debugCallback = GLUtil.setupDebugMessageCallback();
            glfwSwapInterval(0);
            if (visible) {
                glfwShowWindow(handle);
                setCursorCaptured(true);
            }
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    public boolean visible() {
        return visible;
    }

    public long handle() {
        return handle;
    }

    public boolean shouldClose() {
        return glfwWindowShouldClose(handle);
    }

    public void requestClose() {
        glfwSetWindowShouldClose(handle, true);
    }

    public void pollEvents() {
        glfwPollEvents();
    }

    public double time() {
        return glfwGetTime();
    }

    public void framebufferSize(int[] width, int[] height) {
        glfwGetFramebufferSize(handle, width, height);
    }

    public void windowSize(int[] width, int[] height) {
        glfwGetWindowSize(handle, width, height);
    }

    public void swapBuffers() {
        glfwSwapBuffers(handle);
    }

    public void setCursorCaptured(boolean captured) {
        if (visible) glfwSetInputMode(handle, GLFW_CURSOR, captured ? GLFW_CURSOR_DISABLED : GLFW_CURSOR_NORMAL);
    }

    public void setTitle(String title) {
        glfwSetWindowTitle(handle, title);
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (glCapabilitiesCreated) {
            if (debugCallback != null) {
                debugCallback.free();
                debugCallback = null;
            }
            GL.destroy();
            glCapabilitiesCreated = false;
        }
        if (handle != 0) {
            glfwMakeContextCurrent(0);
            glfwDestroyWindow(handle);
            handle = 0;
        }
        if (glfwInitialized) {
            glfwTerminate();
            glfwInitialized = false;
        }
        errorCallback.free();
    }
}
