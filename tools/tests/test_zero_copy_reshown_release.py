import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

from test_vk_pending_completion import function

ROOT = Path(__file__).resolve().parents[2]
SRC = ROOT / 'app/src/main/cpp/waylandcomp/src'

LAYER_HARNESS = r'''
#include <assert.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <unistd.h>
typedef struct ASurfaceTransaction { int unused; } ASurfaceTransaction;
typedef struct ASurfaceControl { int unused; } ASurfaceControl;
typedef struct AHardwareBuffer { int unused; } AHardwareBuffer;
struct vkp_draw;
struct droiddeck_color { int32_t dataspace; };
enum { SC_LAYER_GAME = 0, DROIDDECK_HDR_ZERO_COPY = 0 };
#define ASC_VISIBILITY_SHOW 1
#define ASC_TRANSPARENCY_OPAQUE 2
@SC_LAYER_DEFINE@
struct layer {
    const char *name; int32_t z; ASurfaceControl *sc; int shown; int cur_slot; void *cur_token;
    int first_logged; int recreate_pending; int32_t ds_applied; uint32_t md_applied; float hr_applied;
};
static struct layer g_layer = {.name = "game", .cur_slot = -1};
static ASurfaceTransaction g_tx;
static ASurfaceControl g_sc;
static int set_buffers, callbacks, applies;
static void *callback_prev;
static ASurfaceTransaction *tx_create(void) { return &g_tx; }
static void tx_apply(ASurfaceTransaction *tx) { (void)tx; ++applies; }
static void tx_delete(ASurfaceTransaction *tx) { (void)tx; }
static void set_buffer(ASurfaceTransaction *tx, ASurfaceControl *sc, AHardwareBuffer *b, int fd) {
    (void)tx; (void)sc; (void)b; (void)fd; ++set_buffers;
}
static void set_z(ASurfaceTransaction *tx, ASurfaceControl *sc, int32_t z) { (void)tx; (void)sc; (void)z; }
static void set_i8(ASurfaceTransaction *tx, ASurfaceControl *sc, int8_t v) { (void)tx; (void)sc; (void)v; }
static void set_bool(ASurfaceTransaction *tx, ASurfaceControl *sc, bool v) { (void)tx; (void)sc; (void)v; }
static struct {
    ASurfaceTransaction *(*txCreate)(void);
    void (*txApply)(ASurfaceTransaction *);
    void (*txDelete)(ASurfaceTransaction *);
    void (*setBuffer)(ASurfaceTransaction *, ASurfaceControl *, AHardwareBuffer *, int);
    void (*setZOrder)(ASurfaceTransaction *, ASurfaceControl *, int32_t);
    void (*setVisibility)(ASurfaceTransaction *, ASurfaceControl *, int8_t);
    void (*setBufferTransparency)(ASurfaceTransaction *, ASurfaceControl *, int8_t);
    void (*setEnableBackPressure)(ASurfaceTransaction *, ASurfaceControl *, bool);
} api = {tx_create, tx_apply, tx_delete, set_buffer, set_z, set_i8, set_i8, set_bool};
static struct layer *layer_of(int id) { (void)id; return &g_layer; }
static int ensure_sc(struct layer *l) { l->sc = &g_sc; return 0; }
static int layer_geometry(int w, int h, int sw, int sh, const struct vkp_draw *d, int r[8]) {
    (void)w; (void)h; (void)sw; (void)sh; (void)d; (void)r; return 1;
}
static void sc_layer_hide(void) {}
static void apply_geometry(ASurfaceTransaction *tx, struct layer *l, const int r[8]) { (void)tx; (void)l; (void)r; }
static void apply_frame_rate(ASurfaceTransaction *tx, struct layer *l) { (void)tx; (void)l; }
static void apply_colour(ASurfaceTransaction *tx, struct layer *l, const struct droiddeck_color *c) {
    (void)tx; (void)l; (void)c;
}
static void apply_present_time(ASurfaceTransaction *tx, int game) { (void)tx; (void)game; }
static ASurfaceControl *swap_sc_begin(struct layer *l) {
    if (!l->recreate_pending) return NULL;
    l->recreate_pending = 0;
    return &g_sc;
}
static void retire_ops(ASurfaceTransaction *tx, ASurfaceControl *sc) { (void)tx; (void)sc; }
static void rollback_swap_sc(struct layer *l, ASurfaceControl *old, int was_shown, int32_t ds, uint32_t md, float hr) {
    (void)l; (void)old; (void)was_shown; (void)ds; (void)md; (void)hr;
}
static int add_complete_on(ASurfaceTransaction *tx, struct layer *l, ASurfaceControl *sc, int prev_slot,
                           void *prev_token, int retire) {
    (void)tx; (void)l; (void)sc; (void)prev_slot; (void)retire;
    ++callbacks; callback_prev = prev_token; return 0;
}
static void droiddeck_log(const char *tag, const char *fmt, ...) { (void)tag; (void)fmt; }
static void vkp_signal_first_frame(void) {}
static void droiddeck_color_frame_shown(const struct droiddeck_color *c, int path, uint32_t f) {
    (void)c; (void)path; (void)f;
}
FUNCTIONS
static int show(void *token) {
    AHardwareBuffer ahb;
    set_buffers = callbacks = 0; callback_prev = (void *)1;
    return sc_layer_present_ahb(&ahb, 64, 64, -1, token, 64, 64, NULL, NULL, 0);
}
int main(void) {
    int a, b;
    assert(show(&a) == 0 && set_buffers == 1 && callbacks == 1 && callback_prev == NULL);
    assert(show(&a) == SC_LAYER_ALREADY_SHOWN && set_buffers == 0 && callbacks == 0);
    assert(show(&b) == 0 && set_buffers == 1 && callbacks == 1 && callback_prev == &a);
    g_layer.recreate_pending = 1;
    assert(show(&b) == SC_LAYER_ALREADY_SHOWN && set_buffers == 1 && callbacks == 1 && callback_prev == NULL);
    assert(show(&a) == 0 && callback_prev == &b);
    return 0;
}
'''

SEQUENCE_HARNESS = r'''
#define _GNU_SOURCE
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>
#include <wayland-util.h>
struct wl_listener { struct wl_list link; void (*notify)(struct wl_listener *, void *); };
struct wl_event_source { int unused; };
struct wl_event_loop;
enum { WL_EVENT_READABLE = 1 };
struct wl_client;
struct wl_resource { int id; };
struct surface;
struct vkp_draw;
struct droiddeck_color;
struct dmabuf_buffer { int fd; void *slot; };
typedef struct AHardwareBuffer { int unused; } AHardwareBuffer;
@SC_LAYER_DEFINE@
DEFINES
STRUCT
static struct wl_list g_bufs;
static struct wl_event_loop *g_loop;
static int g_import_failed_logged, g_export_failed_logged;
static unsigned g_stat_zero_copy;
static volatile int64_t g_last_zero_copy_ns;
static struct surface *g_announced;
static struct wl_event_source g_source;
static int releases[3];
static int import_ok = 1;
static int source_removes;
void wl_list_init(struct wl_list *l) { l->prev = l; l->next = l; }
void wl_list_insert(struct wl_list *l, struct wl_list *e) {
    e->next = l->next; e->prev = l; l->next->prev = e; l->next = e;
}
static int fake_ioctl(int fd, unsigned long req, void *arg) {
    struct droiddeck_dma_buf_sync_file *f = arg;
    (void)fd;
    if (req == DROIDDECK_DMA_BUF_IOCTL_EXPORT_SYNC_FILE) { f->fd = open("/dev/null", O_RDONLY | O_CLOEXEC); return 0; }
    assert(req == DROIDDECK_DMA_BUF_IOCTL_IMPORT_SYNC_FILE);
    if (import_ok) return 0;
    errno = ENOTTY;
    return -1;
}
#define ioctl fake_ioctl
static int droiddeck_dmabuf_fd(struct dmabuf_buffer *b) { return b->fd; }
static void **droiddeck_dmabuf_ahb_slot(struct dmabuf_buffer *b) { return &b->slot; }
static const struct droiddeck_color *droiddeck_surface_color(const struct surface *s) { (void)s; return NULL; }
static void droiddeck_surface_describe(const struct surface *s, char *out, size_t n) { (void)s; snprintf(out, n, "s"); }
static void droiddeck_log(const char *tag, const char *fmt, ...) { (void)tag; (void)fmt; }
static int vkp_completion_unknown(void) { return 0; }
static void droiddeck_release_buffer(struct surface *s, struct wl_resource *r, int paced, int64_t since) {
    (void)s; (void)paced; (void)since; ++releases[r->id];
}
static struct wl_event_source *wl_event_loop_add_fd(struct wl_event_loop *l, int fd, uint32_t m,
                                                    int (*cb)(int, uint32_t, void *), void *d) {
    (void)l; (void)fd; (void)m; (void)cb; (void)d; return &g_source;
}
static int wl_event_source_remove(struct wl_event_source *src) {
    assert(src == &g_source);
    ++source_removes;
    return 0;
}
static void maybe_free(struct ahb_buf *ab) { (void)ab; }

static void *g_cur;
static void *g_pending[8];
static int g_npending;
static int sc_layer_present_ahb(AHardwareBuffer *ahb, int w, int h, int acquire_fd, void *token, int sw, int sh,
                                const struct vkp_draw *d, const struct droiddeck_color *c, uint32_t f) {
    (void)ahb; (void)w; (void)h; (void)sw; (void)sh; (void)d; (void)c; (void)f;
    if (acquire_fd >= 0) close(acquire_fd);
    if (token == g_cur) return SC_LAYER_ALREADY_SHOWN;
    if (g_cur) g_pending[g_npending++] = g_cur;
    g_cur = token;
    return 0;
}
static void hide_layer_fake(void) {
    if (g_cur) { g_pending[g_npending++] = g_cur; g_cur = NULL; }
}
FUNCTIONS

static struct dmabuf_buffer bufs[3];
static struct wl_resource res[3];
static struct ahb_buf abs_[3];
static void setup(void) {
    g_cur = NULL;
    g_npending = 0;
    import_ok = 1;
    source_removes = 0;
    memset(releases, 0, sizeof(releases));
    wl_list_init(&g_bufs);
    for (int i = 0; i < 3; i++) {
        bufs[i].fd = 10 + i;
        res[i].id = i;
        memset(&abs_[i], 0, sizeof(abs_[i]));
        abs_[i].id = (uint64_t)(i + 1); abs_[i].b = &bufs[i]; abs_[i].resource = &res[i]; abs_[i].fence_fd = -1;
        abs_[i].display = 1;
        bufs[i].slot = &abs_[i];
        wl_list_insert(&g_bufs, &abs_[i].link);
    }
}
static void show(int i) { assert(ahb_swapchain_present(&bufs[i], NULL, 64, 64, NULL) == 0); }
static void drop(int i) { assert(ahb_swapchain_defer_release(&bufs[i], &res[i], NULL, 0) == 1); }
static void complete_oldest_fd(int fd) {
    assert(g_npending > 0);
    void *token = g_pending[0];
    memmove(g_pending, g_pending + 1, (size_t)(--g_npending) * sizeof(*g_pending));
    handle_released((uint64_t)(uintptr_t)token, fd);
}
static void complete_oldest(void) {
    complete_oldest_fd(open("/dev/null", O_RDONLY | O_CLOEXEC));
}
static void test_aba_callback_after_reshow(void) {
    enum { A, B, C };
    setup();
    show(A);
    drop(A); show(B);
    drop(B); show(A);
    complete_oldest();
    assert(releases[A] == 0 && abs_[A].on_layer == 1);
    complete_oldest();
    assert(releases[B] == 1 && abs_[B].on_layer == 0);
    drop(A); show(C);
    assert(releases[A] == 0);
    complete_oldest();
    assert(releases[A] == 1 && abs_[A].on_layer == 0 && releases[B] == 1 && releases[C] == 0);
}
static void test_reattach_before_render_callback(void) {
    enum { A, B, C };
    setup();
    show(A);
    drop(A); show(B);
    ahb_swapchain_cancel_release(&bufs[A]);
    complete_oldest();
    assert(releases[A] == 0 && abs_[A].on_layer == 0);
    show(A);
    drop(A); show(C);
    complete_oldest();
    assert(releases[B] == 0 && abs_[B].on_layer == 0);
    complete_oldest();
    assert(releases[A] == 1 && abs_[A].on_layer == 0);
}
static void test_already_shown_clears_pending_release(void) {
    enum { A };
    setup();
    show(A);
    drop(A);
    show(A);
    hide_layer_fake();
    complete_oldest();
    assert(releases[A] == 0 && abs_[A].on_layer == 0);
}
static void test_fallback_fence_reshown(void) {
    enum { A, B, C };
    setup();
    import_ok = 0;
    show(A);
    drop(A); show(B);
    int p1[2]; assert(pipe(p1) == 0);
    complete_oldest_fd(p1[0]);
    assert(releases[A] == 0 && abs_[A].on_layer == 0 && abs_[A].fence_src == &g_source);
    ahb_swapchain_cancel_release(&bufs[A]);
    drop(A);
    show(A);
    assert(source_removes == 1 && abs_[A].fence_src == NULL && abs_[A].fence_fd == -1 && abs_[A].on_layer == 1);
    close(p1[1]);
    drop(A); show(C);
    complete_oldest();
    int p2[2]; assert(pipe(p2) == 0);
    complete_oldest_fd(p2[0]);
    assert(releases[A] == 0 && abs_[A].on_layer == 0 && abs_[A].fence_src == &g_source);
    on_fence_readable(p2[0], WL_EVENT_READABLE, &abs_[A]);
    close(p2[1]);
    assert(releases[A] == 1 && source_removes == 2 && abs_[A].fence_src == NULL && abs_[A].fence_fd == -1);
}
static void test_on_fence_readable_ignores_while_on_layer(void) {
    enum { A };
    setup();
    int p[2]; assert(pipe(p) == 0);
    abs_[A].on_layer = 1;
    abs_[A].release_pending = 1;
    abs_[A].fence_src = &g_source;
    abs_[A].fence_fd = p[0];
    on_fence_readable(p[0], WL_EVENT_READABLE, &abs_[A]);
    close(p[1]);
    assert(releases[A] == 0 && abs_[A].release_pending == 1 && abs_[A].fence_src == NULL && abs_[A].fence_fd == -1);
}
int main(void) {
    test_aba_callback_after_reshow();
    test_reattach_before_render_callback();
    test_already_shown_clears_pending_release();
    test_fallback_fence_reshown();
    test_on_fence_readable_ignores_while_on_layer();
    return 0;
}
'''


def compile_and_run(test, source, name):
    cc = shutil.which(os.environ.get('CC', 'cc'))
    if not cc:
        test.fail('A C compiler is required')
    with tempfile.TemporaryDirectory(prefix='droiddeck-reshown-') as tmp:
        probe = Path(tmp) / (name + '.c')
        probe.write_text(source)
        binary = Path(tmp) / name
        built = subprocess.run([cc, '-std=c11', '-Wall', '-Wextra', '-Werror', '-Wno-unused-function',
                                '-Wno-unused-parameter', '-UNDEBUG',
                                '-I', str(SRC.parent / 'prebuilt/include'), str(probe), '-o', str(binary)],
                               capture_output=True, text=True)
        test.assertEqual(built.returncode, 0, built.stdout + built.stderr)
        ran = subprocess.run([str(binary)], capture_output=True, text=True, timeout=10)
        test.assertEqual(ran.returncode, 0, ran.stdout + ran.stderr)


class ZeroCopyReshownReleaseTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        header = (SRC / 'sc_layer.h').read_text()
        cls.already_shown = re.search(r'^#define SC_LAYER_ALREADY_SHOWN .*$', header, re.M).group()

    def test_layer_reports_a_buffer_that_is_already_showing(self):
        text = (SRC / 'sc_layer.c').read_text()
        source = LAYER_HARNESS.replace('@SC_LAYER_DEFINE@', self.already_shown)
        source = source.replace('FUNCTIONS', function(text, 'sc_layer_present_ahb'))
        compile_and_run(self, source, 'layer')

    def test_buffer_shown_again_is_released_only_after_its_last_showing(self):
        ahb = (SRC / 'ahb_swapchain.c').read_text()
        defines = '\n'.join(re.findall(r'^(?:struct droiddeck_dma_buf_sync_file \{.*?\};|#define DROIDDECK_DMA_BUF_\w+ .*)$',
                                       ahb, re.M))
        struct = re.search(r'struct ahb_buf \{.*?\n\};', ahb, re.S).group()
        names = ('now_ns', 'find_buf', 'send_deferred_release', 'on_fence_readable', 'handle_released',
                 'ahb_swapchain_present', 'ahb_swapchain_defer_release', 'ahb_swapchain_cancel_release')
        source = SEQUENCE_HARNESS.replace('@SC_LAYER_DEFINE@', self.already_shown).replace('DEFINES', defines)
        source = source.replace('STRUCT', struct).replace('FUNCTIONS', '\n'.join(function(ahb, n) for n in names))
        compile_and_run(self, source, 'sequence')

    def test_compositor_cancels_and_guards_reattached_zero_copy_releases(self):
        comp = (SRC / 'compositor.c').read_text()
        self.assertIn('ahb_swapchain_cancel_release(b);', function(comp, 'take_dmabuf'))
        self.assertIn('buffer_shown_elsewhere(buffer, NULL)', function(comp, 'droiddeck_release_buffer'))


if __name__ == '__main__':
    unittest.main()
