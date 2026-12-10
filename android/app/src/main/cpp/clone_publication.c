#include <errno.h>
#include <dirent.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <linux/fs.h>
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

JNIEXPORT jint JNICALL Java_com_roxum_ClonePublication_renameNoReplace(
        JNIEnv *env, jobject self, jbyteArray source, jbyteArray destination) {
    (void) self;
    jbyte *from = (*env)->GetByteArrayElements(env, source, NULL);
    if (from == NULL) return ENOMEM;
    jbyte *to = (*env)->GetByteArrayElements(env, destination, NULL);
    int error = ENOMEM;
    if (to != NULL) {
        // Android's libc exposes renameat2 from API 30; the syscall also
        // works on older kernels/filesystems that support RENAME_NOREPLACE.
        int result = syscall(SYS_renameat2, AT_FDCWD, from, AT_FDCWD, to, RENAME_NOREPLACE);
        error = result == 0 ? 0 : errno;
        (*env)->ReleaseByteArrayElements(env, destination, to, JNI_ABORT);
    }
    (*env)->ReleaseByteArrayElements(env, source, from, JNI_ABORT);
    return error;
}

// A relative name is always looked up through the open parent directory. Linux
// allows names to be replaced by other processes even while a directory is open.
// Keep the identities of the entries we created so we can detect interference.
struct entry {
    char *name;
    struct stat stat;
    bool owned;
    struct entry *children;
    struct entry *next;
};

struct publication {
    JNIEnv *env;
    jobject clone;
    jmethodID can_continue;
    jmethodID claim;
    char *buffer;
    const char *failed_step;
    int error;
};

enum publication_result {
    READY, NOT_CREATED, EXISTS, DISCARDED, RETAINED
};

static bool failed(struct publication *pub, const char *step, int error) {
    if (pub->failed_step == NULL) {
        pub->failed_step = step;
        pub->error = error;
    }
    return false;
}

static bool same_entry(const struct stat *a, const struct stat *b) {
    return a->st_ino == b->st_ino && a->st_dev == b->st_dev && a->st_mode == b->st_mode &&
           (S_ISDIR(a->st_mode) || (a->st_size == b->st_size &&
           a->st_mtim.tv_sec == b->st_mtim.tv_sec && a->st_mtim.tv_nsec == b->st_mtim.tv_nsec &&
           a->st_ctim.tv_sec == b->st_ctim.tv_sec && a->st_ctim.tv_nsec == b->st_ctim.tv_nsec));
}

static bool matches(int parent, const struct entry *entry) {
    struct stat current;
    return entry->owned && fstatat(parent, entry->name, &current, AT_SYMLINK_NOFOLLOW) == 0 &&
           same_entry(&entry->stat, &current);
}

static bool keep_going(struct publication *pub) {
    return (*pub->env)->CallBooleanMethod(pub->env, pub->clone, pub->can_continue) == JNI_TRUE &&
           !(*pub->env)->ExceptionCheck(pub->env);
}

static void free_entries(struct entry *child) {
    while (child != NULL) {
        struct entry *next = child->next;
        free_entries(child->children);
        free(child->name);
        free(child);
        child = next;
    }
}

static bool remember(int parent, struct entry *entry) {
    entry->owned = fstatat(parent, entry->name, &entry->stat, AT_SYMLINK_NOFOLLOW) == 0;
    return entry->owned;
}

static int open_directory(int parent, const char *name) {
    return openat(parent, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
}

static int create_directory(int parent, struct entry *entry, mode_t mode) {
    if (mkdirat(parent, entry->name, mode & 0777) != 0) return -1;
    int fd = open_directory(parent, entry->name);
    if (fd >= 0 && fstat(fd, &entry->stat) == 0) {
        entry->owned = true;
        if (matches(parent, entry)) return fd;
        entry->owned = false;
    }
    if (fd >= 0) close(fd);
    return -1;
}

static bool copy_link(struct publication *pub, int source, int target, struct entry *entry) {
    char link[PATH_MAX];
    ssize_t size = readlinkat(source, entry->name, link, sizeof(link));
    if (size < 0) return failed(pub, "read-symlink", errno);
    if (size == sizeof(link)) return failed(pub, "read-symlink", ENAMETOOLONG);
    link[size] = '\0';
    if (symlinkat(link, target, entry->name) != 0) return failed(pub, "create-symlink", errno);
    return remember(target, entry) || failed(pub, "stat-symlink", errno);
}

static bool copy_data(struct publication *pub, int from, int to) {
    while (keep_going(pub)) {
        ssize_t bytes = TEMP_FAILURE_RETRY(read(from, pub->buffer, 128 * 1024));
        if (bytes <= 0) return bytes == 0 || failed(pub, "read-file", errno);
        for (ssize_t offset = 0; offset < bytes;) {
            if (!keep_going(pub)) return false;
            ssize_t count = TEMP_FAILURE_RETRY(write(to, pub->buffer + offset, bytes - offset));
            if (count <= 0) return failed(pub, "write-file", count == 0 ? EIO : errno);
            offset += count;
        }
    }
    return false;
}

static bool copy_file(struct publication *pub, int source, int target, struct entry *entry, mode_t mode) {
    // Android's FUSE create path can run cleanup after a failed create. Avoid
    // invoking it for an already visible collision. O_EXCL is still required
    // for names that appear after this check.
    struct stat found;
    if (fstatat(target, entry->name, &found, AT_SYMLINK_NOFOLLOW) == 0)
        return failed(pub, "destination-file-exists", EEXIST);
    if (errno != ENOENT) return failed(pub, "check-destination-file", errno);

    int from = openat(source, entry->name, O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC);
    if (from < 0) return failed(pub, "open-source-file", errno);
    struct stat original;
    bool ok = fstat(from, &original) == 0 || failed(pub, "stat-source-file", errno);
    ok = ok && (S_ISREG(original.st_mode) || failed(pub, "source-file-type", 0));
    if (!ok) {
        close(from);
        return false;
    }
    int to = openat(target, entry->name, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC,
                    mode & 0777);
    if (to < 0) {
        failed(pub, "create-file", errno);
        close(from);
        return false;
    }
    ok = copy_data(pub, from, to);
    if (ok) {
        struct stat created;
        ok = (fstat(to, &created) == 0 || failed(pub, "stat-created-file", errno)) &&
             ((created.st_mode & 0777) == (mode & 0777) || fchmod(to, mode & 0777) == 0 ||
              failed(pub, "chmod-file", errno)) &&
             (fsync(to) == 0 || failed(pub, "sync-file", errno));
    }
    entry->owned = fstat(to, &entry->stat) == 0;
    if (!entry->owned) failed(pub, "stat-copied-file", errno);
    if (ok && entry->owned && (entry->stat.st_mode & 0777) != (mode & 0777))
        ok = failed(pub, "verify-file-mode", 0);
    if (close(to) != 0) ok = failed(pub, "close-file", errno);
    close(from);
    return ok && entry->owned;
}

static DIR *read_directory(int fd) {
    int read_fd = open_directory(fd, ".");
    if (read_fd < 0) return NULL;
    DIR *stream = fdopendir(read_fd);
    if (stream == NULL) close(read_fd);
    return stream;
}

static bool dot_entry(const char *name) {
    return strcmp(name, ".") == 0 || strcmp(name, "..") == 0;
}

static bool sync_directory(int fd) {
    // Some shared-storage implementations do not offer directory fsync.
    return fsync(fd) == 0 || errno == EINVAL || errno == EOPNOTSUPP || errno == ENOSYS;
}

static bool copy_tree(struct publication *pub, int source, int target, struct entry *dir) {
    DIR *stream = read_directory(source);
    if (stream == NULL) return failed(pub, "open-source-directory-stream", errno);
    bool ok = false;
    while (keep_going(pub)) {
        errno = 0;
        struct dirent *item = readdir(stream);
        if (item == NULL) {
            ok = errno == 0 || failed(pub, "read-source-directory", errno);
            break;
        }
        if (dot_entry(item->d_name)) continue;
        struct stat attrs;
        if (fstatat(source, item->d_name, &attrs, AT_SYMLINK_NOFOLLOW) != 0) {
            failed(pub, "stat-source-entry", errno);
            break;
        }
        struct entry *child = calloc(1, sizeof(*child));
        if (child == NULL) {
            failed(pub, "allocate-entry", ENOMEM);
            break;
        }
        child->name = strdup(item->d_name);
        if (child->name == NULL) {
            free(child);
            failed(pub, "allocate-name", ENOMEM);
            break;
        }
        child->next = dir->children;
        dir->children = child;
        if (S_ISDIR(attrs.st_mode)) {
            int from = open_directory(source, child->name);
            if (from < 0) {
                failed(pub, "open-source-subdirectory", errno);
                break;
            }
            int to = create_directory(target, child, attrs.st_mode);
            bool copied = (to >= 0 || failed(pub, "create-subdirectory", errno)) &&
                          copy_tree(pub, from, to, child);
            if (to >= 0) close(to);
            close(from);
            if (!copied) break;
        } else if (S_ISLNK(attrs.st_mode)) {
            if (!copy_link(pub, source, target, child)) break;
        } else if (S_ISREG(attrs.st_mode)) {
            if (!copy_file(pub, source, target, child, attrs.st_mode)) break;
        } else {
            failed(pub, "source-entry-type", 0);
            break;
        }
    }
    closedir(stream);
    return ok && (sync_directory(target) || failed(pub, "sync-directory", errno));
}

// Validate without following links or deleting anything. Counting also
// detects foreign additions, including entries whose creation failed above.
static bool validate_tree(int fd, const struct entry *dir, struct publication *pub) {
    size_t expected = 0, actual = 0;
    for (const struct entry *child = dir->children; child != NULL; child = child->next) {
        if (pub != NULL && !keep_going(pub)) return false;
        if (!child->owned) continue;
        if (!matches(fd, child)) return false;
        ++expected;
        if (S_ISDIR(child->stat.st_mode)) {
            int next = open_directory(fd, child->name);
            if (next < 0) return false;
            struct stat current;
            bool valid = fstat(next, &current) == 0 && same_entry(&child->stat, &current) &&
                         validate_tree(next, child, pub);
            close(next);
            if (!valid) return false;
        }
    }
    DIR *stream = read_directory(fd);
    if (stream == NULL) return false;
    struct dirent *item;
    do {
        errno = 0;
        item = readdir(stream);
        if (item != NULL && !dot_entry(item->d_name)) ++actual;
    } while (item != NULL && actual <= expected);
    bool valid = errno == 0 && actual == expected;
    closedir(stream);
    return valid;
}

static bool discard_tree(int fd, const struct entry *dir) {
    // Stop on any observed change. unlinkat has no atomic compare-and-remove
    // operation: a different writer can still replace a name after its check.
    for (const struct entry *child = dir->children; child != NULL; child = child->next) {
        if (!child->owned) continue;
        if (!matches(fd, child)) return false;
        if (S_ISDIR(child->stat.st_mode)) {
            int next = open_directory(fd, child->name);
            if (next < 0) return false;
            struct stat current;
            bool removed = fstat(next, &current) == 0 && same_entry(&child->stat, &current) &&
                           discard_tree(next, child);
            close(next);
            if (!removed || !matches(fd, child) || unlinkat(fd, child->name, AT_REMOVEDIR) != 0)
                return false;
        } else if (unlinkat(fd, child->name, 0) != 0) {
            return false;
        }
    }
    return true;
}

static enum publication_result fill(
        struct publication *pub, int source, int parent, const char *parent_path, const char *name) {
    struct entry root = {.name = (char *) name};
    if (!keep_going(pub)) return NOT_CREATED;
    // No separate existence test: only successful mkdir claims a destination.
    if (mkdirat(parent, name, 0777) != 0) {
        if (errno == EEXIST) return EXISTS;
        failed(pub, "create-destination", errno);
        struct stat current;
        // A FUSE daemon can report a late failure after creating the entry.
        // A failed mkdir gives us no authority to remove a surviving name.
        return fstatat(parent, name, &current, AT_SYMLINK_NOFOLLOW) != 0 && errno == ENOENT
               ? NOT_CREATED : RETAINED;
    }
    int target = open_directory(parent, name);
    if (target < 0) {
        failed(pub, "open-destination", errno);
        return RETAINED;
    }
    root.owned = fstat(target, &root.stat) == 0;
    enum publication_result result = RETAINED;
    struct stat opened_parent;
    struct stat named_parent;
    bool initial = (matches(parent, &root) || failed(pub, "stat-destination", 0)) &&
                   (validate_tree(target, &root, NULL) || failed(pub, "destination-not-empty", 0));
    if (initial && copy_tree(pub, source, target, &root) &&
        (sync_directory(parent) || failed(pub, "sync-destination-parent", errno)) &&
        (validate_tree(target, &root, pub) || failed(pub, "validate-destination-tree", 0)) &&
        (matches(parent, &root) || failed(pub, "verify-destination", 0)) &&
        ((fstat(parent, &opened_parent) == 0 && lstat(parent_path, &named_parent) == 0 &&
          same_entry(&opened_parent, &named_parent)) || failed(pub, "verify-destination-parent", 0)) &&
        (*pub->env)->CallBooleanMethod(pub->env, pub->clone, pub->claim) == JNI_TRUE &&
        !(*pub->env)->ExceptionCheck(pub->env)) {
        result = READY;
    } else if (initial && matches(parent, &root) && validate_tree(target, &root, NULL) &&
               discard_tree(target, &root) && matches(parent, &root) &&
               unlinkat(parent, name, AT_REMOVEDIR) == 0) {
        result = DISCARDED;
    }
    if (result == RETAINED) failed(pub, "discard-destination", 0);
    close(target);
    free_entries(root.children);
    return result;
}

static bool single_component(const char *name) {
    return *name != '\0' && strchr(name, '/') == NULL && !dot_entry(name);
}

static int open_publication_directory(struct publication *pub, int parent, const char *name, const char *step) {
    int fd = open_directory(parent, name);
    if (fd < 0) failed(pub, step, errno);
    return fd;
}

JNIEXPORT jint JNICALL Java_com_roxum_ClonePublication_fillNoReplace(
        JNIEnv *env, jobject self, jbyteArray parent, jbyteArray attempt, jbyteArray name, jobject clone) {
    (void) self;
    jbyte *dst = (*env)->GetByteArrayElements(env, parent, NULL);
    if (dst == NULL) return NOT_CREATED;
    jbyte *src = (*env)->GetByteArrayElements(env, attempt, NULL);
    jbyte *basename = src == NULL ? NULL : (*env)->GetByteArrayElements(env, name, NULL);
    enum publication_result result = NOT_CREATED;
    if (basename != NULL && single_component((const char *) basename) && single_component((const char *) src)) {
        jclass type = (*env)->GetObjectClass(env, clone);
        struct publication pub = {.env = env, .clone = clone};
        pub.can_continue = (*env)->GetMethodID(env, type, "canContinuePublication", "()Z");
        if (pub.can_continue != NULL) pub.claim = (*env)->GetMethodID(env, type, "claimPublication", "()Z");
        if (pub.claim != NULL) {
            int to = open_publication_directory(&pub, AT_FDCWD, (const char *) dst, "open-destination-parent");
            int staging_root = to < 0 ? -1 :
                open_publication_directory(&pub, to, ".roxum-clone-tmp", "open-staging-root");
            int staging = staging_root < 0 ? -1 :
                open_publication_directory(&pub, staging_root, (const char *) src, "open-staging-attempt");
            int from = staging < 0 ? -1 :
                open_publication_directory(&pub, staging, "checkout", "open-checkout");
            pub.buffer = malloc(128 * 1024);
            if (pub.buffer == NULL) failed(&pub, "allocate-copy-buffer", ENOMEM);
            if (from >= 0 && pub.buffer != NULL)
                result = fill(&pub, from, to, (const char *) dst, (const char *) basename);
            free(pub.buffer);
            if (from >= 0) close(from);
            if (staging >= 0) close(staging);
            if (staging_root >= 0) close(staging_root);
            if (to >= 0) close(to);
            if (pub.failed_step != NULL && !(*env)->ExceptionCheck(env)) {
                jmethodID log = (*env)->GetMethodID(env, type, "logPublicationFailure", "(Ljava/lang/String;I)V");
                if (log != NULL) {
                    jstring step = (*env)->NewStringUTF(env, pub.failed_step);
                    if (step != NULL) (*env)->CallVoidMethod(env, clone, log, step, pub.error);
                }
            }
        }
    }
    if (basename != NULL) (*env)->ReleaseByteArrayElements(env, name, basename, JNI_ABORT);
    if (src != NULL) (*env)->ReleaseByteArrayElements(env, attempt, src, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, parent, dst, JNI_ABORT);
    return result;
}
