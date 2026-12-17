#include <pthread.h>
#include <stdint.h>

typedef int (*goat_protect_callback)(uintptr_t fd);

static pthread_mutex_t callback_mutex = PTHREAD_MUTEX_INITIALIZER;
static goat_protect_callback current_callback = 0;

void setProtectCallback(void *callback) {
    pthread_mutex_lock(&callback_mutex);
    current_callback = (goat_protect_callback)callback;
    pthread_mutex_unlock(&callback_mutex);
}

int callProtectCallback(uintptr_t fd) {
    pthread_mutex_lock(&callback_mutex);
    goat_protect_callback callback = current_callback;
    pthread_mutex_unlock(&callback_mutex);
    if (callback == 0) return 0;
    return callback(fd);
}
