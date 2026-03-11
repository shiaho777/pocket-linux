/*
 * PocketLinux Terminal JNI
 * 
 * Native implementation for PTY operations on Android
 */

#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <pty.h>
#include <android/log.h>

#define LOG_TAG "TerminalJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// Helper to throw Java exception
static void throw_exception(JNIEnv *env, const char *class_name, const char *msg) {
    jclass cls = (*env)->FindClass(env, class_name);
    if (cls != NULL) {
        (*env)->ThrowNew(env, cls, msg);
        (*env)->DeleteLocalRef(env, cls);
    }
}

// Convert Java String array to C string array
static char **java_string_array_to_c(JNIEnv *env, jobjectArray jarray, int *count) {
    if (jarray == NULL) {
        *count = 0;
        return NULL;
    }
    
    int len = (*env)->GetArrayLength(env, jarray);
    char **result = (char **)malloc((len + 1) * sizeof(char *));
    
    for (int i = 0; i < len; i++) {
        jstring jstr = (jstring)(*env)->GetObjectArrayElement(env, jarray, i);
        const char *str = (*env)->GetStringUTFChars(env, jstr, NULL);
        result[i] = strdup(str);
        (*env)->ReleaseStringUTFChars(env, jstr, str);
        (*env)->DeleteLocalRef(env, jstr);
    }
    result[len] = NULL;
    *count = len;
    
    return result;
}

// Free C string array
static void free_string_array(char **array, int count) {
    if (array == NULL) return;
    for (int i = 0; i < count; i++) {
        free(array[i]);
    }
    free(array);
}

/*
 * Create a PTY and fork a child process
 * 
 * Returns: int array [master_fd, pid]
 */
JNIEXPORT jintArray JNICALL
Java_dev_pocketlinux_terminal_TerminalJNI_createPty(
    JNIEnv *env,
    jclass clazz,
    jstring jpath,
    jobjectArray jargs,
    jobjectArray jenv,
    jstring jcwd,
    jint columns,
    jint rows
) {
    int master_fd, slave_fd;
    pid_t pid;
    struct winsize ws = {
        .ws_row = (unsigned short)rows,
        .ws_col = (unsigned short)columns,
        .ws_xpixel = 0,
        .ws_ypixel = 0
    };
    
    // Open PTY
    if (openpty(&master_fd, &slave_fd, NULL, NULL, &ws) == -1) {
        throw_exception(env, "java/io/IOException", "Failed to open PTY");
        return NULL;
    }
    
    // Fork
    pid = fork();
    if (pid == -1) {
        close(master_fd);
        close(slave_fd);
        throw_exception(env, "java/io/IOException", "Failed to fork");
        return NULL;
    }
    
    if (pid == 0) {
        // Child process
        close(master_fd);
        
        // Create new session
        setsid();
        
        // Set controlling terminal
        ioctl(slave_fd, TIOCSCTTY, 0);
        
        // Redirect stdio
        dup2(slave_fd, STDIN_FILENO);
        dup2(slave_fd, STDOUT_FILENO);
        dup2(slave_fd, STDERR_FILENO);
        
        if (slave_fd > STDERR_FILENO) {
            close(slave_fd);
        }
        
        // Change directory
        if (jcwd != NULL) {
            const char *cwd = (*env)->GetStringUTFChars(env, jcwd, NULL);
            if (chdir(cwd) == -1) {
                LOGE("Failed to chdir to %s: %s", cwd, strerror(errno));
            }
            (*env)->ReleaseStringUTFChars(env, jcwd, cwd);
        }
        
        // Set environment variables
        if (jenv != NULL) {
            int env_count;
            char **env_array = java_string_array_to_c(env, jenv, &env_count);
            for (int i = 0; i < env_count; i++) {
                putenv(env_array[i]);
                // Don't free - putenv uses the string directly
            }
            free(env_array);
        }
        
        // Get path and args
        const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
        int args_count;
        char **args = java_string_array_to_c(env, jargs, &args_count);
        
        // Build argv (path + args + NULL)
        char **argv = (char **)malloc((args_count + 2) * sizeof(char *));
        argv[0] = strdup(path);
        for (int i = 0; i < args_count; i++) {
            argv[i + 1] = args[i];
        }
        argv[args_count + 1] = NULL;
        
        // Execute
        execvp(path, argv);
        
        // If we get here, exec failed
        LOGE("execvp failed: %s", strerror(errno));
        _exit(127);
    }
    
    // Parent process
    close(slave_fd);
    
    // Set master to non-blocking
    int flags = fcntl(master_fd, F_GETFL, 0);
    fcntl(master_fd, F_SETFL, flags | O_NONBLOCK);
    
    // Return [master_fd, pid]
    jintArray result = (*env)->NewIntArray(env, 2);
    jint values[2] = {master_fd, pid};
    (*env)->SetIntArrayRegion(env, result, 0, 2, values);
    
    LOGI("Created PTY: master_fd=%d, pid=%d", master_fd, pid);
    
    return result;
}

/*
 * Set PTY window size
 */
JNIEXPORT void JNICALL
Java_dev_pocketlinux_terminal_TerminalJNI_setPtySize(
    JNIEnv *env,
    jclass clazz,
    jint fd,
    jint columns,
    jint rows
) {
    struct winsize ws = {
        .ws_row = (unsigned short)rows,
        .ws_col = (unsigned short)columns,
        .ws_xpixel = 0,
        .ws_ypixel = 0
    };
    
    if (ioctl(fd, TIOCSWINSZ, &ws) == -1) {
        LOGE("Failed to set PTY size: %s", strerror(errno));
    }
}

/*
 * Wait for child process (non-blocking)
 * Returns exit status or -1 if still running
 */
JNIEXPORT jint JNICALL
Java_dev_pocketlinux_terminal_TerminalJNI_waitPid(
    JNIEnv *env,
    jclass clazz,
    jint pid
) {
    int status;
    int result = waitpid(pid, &status, WNOHANG);
    
    if (result == 0) {
        return -1;  // Still running
    } else if (result == -1) {
        return -2;  // Error
    } else if (WIFEXITED(status)) {
        return WEXITSTATUS(status);
    } else if (WIFSIGNALED(status)) {
        return 128 + WTERMSIG(status);
    }
    
    return -2;
}

/*
 * Close file descriptor
 */
JNIEXPORT void JNICALL
Java_dev_pocketlinux_terminal_TerminalJNI_closeFd(
    JNIEnv *env,
    jclass clazz,
    jint fd
) {
    close(fd);
}
