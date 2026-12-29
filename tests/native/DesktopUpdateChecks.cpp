#include <algorithm>
#include <cstdint>
#include <cstring>
#include <cstdlib>
#include <iostream>
#include <memory>
#include <optional>
#include <utility>
#include <vector>
#include <windows.h>
#include <dxgi1_2.h>
#include <d3d11.h>

struct Output {
  std::vector<DXGI_OUTDUPL_MOVE_RECT> moves;
  std::vector<RECT> dirty;
  HRESULT move_status = S_OK, dirty_status = S_OK;
  int queries = 0;

  template<class T>
  HRESULT read(const std::vector<T> &list, UINT limit, T *out, UINT *bytes, HRESULT status) {
    ++queries;
    if (FAILED(status)) return status;
    *bytes = list.size() * sizeof(T);
    if (*bytes > limit) return DXGI_ERROR_MORE_DATA;
    std::copy(list.begin(), list.end(), out);
    return S_OK;
  }

  HRESULT GetFrameMoveRects(UINT limit, DXGI_OUTDUPL_MOVE_RECT *out, UINT *bytes) {
    return read(moves, limit, out, bytes, move_status);
  }

  HRESULT GetFrameDirtyRects(UINT limit, RECT *out, UINT *bytes) {
    return read(dirty, limit, out, bytes, dirty_status);
  }
};

#define IDXGIOutputDuplication Output
#include "update_box.inc"
#undef IDXGIOutputDuplication

enum class capture_e { ok, reinit };
struct Copies {
  unsigned full = 0, partial = 0;
  D3D11_BOX region {};
  void CopyResource(int *dst, int *src) {
    if (*dst != 1 || *src != 2) std::abort();
    ++full;
  }
  void CopySubresourceRegion(int *dst, UINT level, UINT x, UINT y, UINT z, int *src, UINT src_level, const D3D11_BOX *box) {
    if (*dst != 1 || *src != 2 || level || src_level || z || x != box->left || y != box->top || box->front || box->back != 1) std::abort();
    ++partial;
    region = *box;
  }
};

struct Display {
  const int width = 100, height = 90;
  DXGI_FORMAT capture_format = DXGI_FORMAT_UNKNOWN;
  DXGI_MODE_ROTATION display_rotation = DXGI_MODE_ROTATION_IDENTITY;
  DXGI_OUTDUPL_FRAME_INFO frame_info {};
  struct { std::unique_ptr<Output> dup = std::make_unique<Output>(); } dup;
  std::unique_ptr<int> texture, src = std::make_unique<int>(2);

  capture_e update(Copies *device_ctx) {
    D3D11_BOX update {};
#include "reuse.inc"
    if (!reuse_texture) {
      capture_format = DXGI_FORMAT_B8G8R8A8_UNORM;
      texture = std::make_unique<int>(1);
    }
#include "copy.inc"
    if (update.right != device_ctx->region.right || update.bottom != device_ctx->region.bottom) std::abort();
    return capture_e::ok;
  }
};

struct cursor_t {
  int x, y;
  DXGI_OUTDUPL_POINTER_SHAPE_INFO shape_info;
};
struct img_t {
  int width = 9, height = 7, pixel_pitch = 4, row_pitch = 48;
  std::vector<std::uint8_t> storage = std::vector<std::uint8_t>(row_pitch * height + 64, 0xcc);
  std::uint8_t *data = storage.data();
  std::optional<D3D11_BOX> desktop_cursor;
};
#include "cursor_box.inc"
#include "desktop_pitch.inc"
#include "copy_desktop.inc"

static int rotation_checks() {
  int count = 0;
  auto check = [&](bool ok, const char *name) {
    if (!ok) { std::cerr << "FAIL rotation " << name << '\n'; std::exit(1); }
    ++count;
  };
  for (auto [w,h] : {std::pair{3,2}, {65,39}, {39,65}, {1366,768}, {1600,720}}) {
    for (int turn = 0; turn < 4; ++turn) {
      const auto display_rotation = DXGI_MODE_ROTATION(DXGI_MODE_ROTATION_IDENTITY + turn);
      const UINT width_before_rotation = w, height_before_rotation = h;
      auto img_out = std::make_shared<img_t>();
      auto *img = img_out.get();
      img->width = turn % 2 ? h : w;
      img->height = turn % 2 ? w : h;
      D3D11_TEXTURE2D_DESC t {};
#include "stage.inc"
      check(t.Width == UINT(w) && t.Height == UINT(h), "staging size");
      auto validate = [](UINT width_before_rotation, UINT height_before_rotation, D3D11_TEXTURE2D_DESC desc) {
        using namespace std::literals;
#define BOOST_LOG(level) if (false) std::clog
#include "dimensions.inc"
#undef BOOST_LOG
        return capture_e::ok;
      };
      check(validate(w, h, t) == capture_e::ok, "native texture");
      check(validate(w+1, h, t) == capture_e::reinit && validate(w, h+1, t) == capture_e::reinit, "mode race");
      const int stride = w * 4 + 12;
      std::vector<std::uint8_t> pixels(stride * h, 0x5a);
      D3D11_MAPPED_SUBRESOURCE img_info {pixels.data(), UINT(stride), 0};
      img->row_pitch = desktop_pitch(img_info, *img, display_rotation);
      check(img->row_pitch == (turn % 2 ? h * 4 : stride), "output pitch");
      img->storage.assign(img->row_pitch * img->height + 64, 0xcc);
      img->data = img->storage.data();
      auto want = img->storage;
      for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
          const std::uint32_t value = 0x91340000u + y * w + x;
          std::memcpy(pixels.data() + y * stride + x * 4, &value, 4);
          // Forward-map each marker by repeated quarter turns, independently of the reader.
          int dx = x, dy = y, rows = h;
          for (int step = 0; step < turn; ++step) {
            int next = rows - 1 - dy;
            dy = dx; dx = next; rows = step % 2 ? h : w;
          }
          std::memcpy(want.data() + dy * img->row_pitch + dx * 4, &value, 4);
        }
      }
      if (!turn) std::copy(pixels.begin(), pixels.end(), want.begin());
      std::weak_ptr<img_t> previous_image;
      D3D11_BOX update {};
      for (int frame = 0; frame < 2; ++frame) {
#include "take.inc"
#include "send.inc"
        check(img->storage == want && img->desktop_cursor && !img->desktop_cursor->right,
              frame ? "pointer-only refresh" : "all BGRA pixels and guard");
        img->desktop_cursor = D3D11_BOX{0,0,0,1,1,1};
        std::memset(img->data, 0xee, 4);
      }
    }
  }
  return count;
}

static int ram_checks() {
  const auto display_rotation = DXGI_MODE_ROTATION_IDENTITY;
  int count = 0;
  auto require = [&](bool ok, const char *name) {
    if (!ok) { std::cerr << "FAIL RAM " << name << '\n'; std::exit(1); }
    ++count;
  };
  auto a = std::make_shared<img_t>(), b = std::make_shared<img_t>();
  auto shape = [&](int x, int y, UINT type, UINT w, UINT h, D3D11_BOX want) {
    const auto box = cursor_box({x, y, {type, w, h, 0, {}}}, *a);
    require(box.left == want.left && box.top == want.top && box.right == want.right &&
            box.bottom == want.bottom && box.front == 0 && box.back == want.back, "pointer clip");
    return box;
  };
  const auto color = DXGI_OUTDUPL_POINTER_SHAPE_TYPE_COLOR;
  const auto tl = shape(-2,-1,color,4,4,{0,0,0,2,3,1});
  const auto br = shape(7,5,DXGI_OUTDUPL_POINTER_SHAPE_TYPE_MASKED_COLOR,8,9,{7,5,0,9,7,1});
  const auto mono = shape(1,2,DXGI_OUTDUPL_POINTER_SHAPE_TYPE_MONOCHROME,5,6,{1,2,0,6,5,1});
  shape(-8,2,color,8,3,{});
  shape(9,2,color,2,3,{});
  shape(3,7,color,2,3,{});
  shape(1,-4,color,3,4,{});
  shape(7,6,color,UINT_MAX,UINT_MAX,{7,6,0,9,7,1});

  std::weak_ptr<img_t> previous_image;
  const D3D11_BOX one{8,6,0,9,7,1};
  auto frame = [&](const char *name, const std::shared_ptr<img_t> &img_out, D3D11_BOX update, D3D11_BOX pointer, bool full) {
    auto *img = img_out.get();
    auto expected = img->storage;
    const auto n = img->row_pitch * img->height;
    std::vector<std::uint8_t> source(n);
    for (int i = 0; i < n; ++i) source[i] = std::uint8_t(i * 73 + count);
    const auto old = img->desktop_cursor.value_or(D3D11_BOX{});
    auto inside = [](UINT x, UINT y, const D3D11_BOX &r) {
      return x >= r.left && x < r.right && y >= r.top && y < r.bottom;
    };
    for (int i = 0; i < n; ++i) {
      const UINT x = i % img->row_pitch / img->pixel_pitch, y = i / img->row_pitch;
      if (full || inside(x,y,update) || inside(x,y,old)) expected[i] = source[i];
    }
    D3D11_MAPPED_SUBRESOURCE img_info {source.data(), UINT(img->row_pitch), 0};
#include "take.inc"
#include "send.inc"
    require(img->storage == expected && img->desktop_cursor && !img->desktop_cursor->right &&
            previous_image.lock() == img_out, name);
    img->desktop_cursor = pointer;
    for (UINT y = pointer.top; y < pointer.bottom; ++y)
      for (UINT x = pointer.left; x < pointer.right; ++x)
        std::memset(img->data + y * img->row_pitch + x * img->pixel_pitch, 0xee, img->pixel_pitch);
  };
  frame("first",a,one,tl,true);
  frame("disjoint pointer and last pixel",a,one,br,false);
  frame("overlap",a,one,mono,false);
  frame("monochrome",a,tl,{},false);
  frame("hidden",a,one,{},false);
  frame("missing delta",a,{},br,true);
  frame("switch",b,one,tl,true);
  frame("switch back",a,one,tl,true);
  auto *img = a.get();
#include "allocate.inc"
  frame("reallocated",a,one,br,true);
#include "dummy.inc"
  frame("dummy",a,one,tl,true);
  {
#include "take.inc"
    require(!previous.expired() && previous_image.expired(), "interrupted after acquire");
  }
  frame("after interruption",a,one,tl,true);
  frame("new chain",a,one,{},false);
  require(a.use_count() == 1 && b.use_count() == 1, "pool released");
  return count;
}

int main() {
  Display display;
  auto &output = *display.dup.dup;
  int tested = 0;
  auto check = [&](const char *name, int queries, RECT want = {}, bool lost = false) {
    Copies calls;
    output.queries = 0;
    const auto result = display.update(&calls);
    const bool partial = want.right != 0;
    const auto &b = calls.region;
    if (result != (lost ? capture_e::reinit : capture_e::ok) || output.queries != queries ||
        calls.full != unsigned(!partial && !lost) || calls.partial != unsigned(partial) ||
        (partial && (b.left != UINT(want.left) || b.top != UINT(want.top) || b.right != UINT(want.right) || b.bottom != UINT(want.bottom)))) {
      std::cerr << "FAIL " << name << '\n';
      std::exit(1);
    }
    ++tested;
  };

  display.frame_info.TotalMetadataBufferSize = 64;
  output.dirty = {{12, 11, 16, 68}};
  check("first frame", 0);
  check("dirty only", 2, output.dirty.front());
  display.texture.reset();
  check("recreated texture", 0);
  display.capture_format = DXGI_FORMAT_UNKNOWN;
  check("new duplication", 0);
  display.frame_info.ProtectedContentMaskedOut = TRUE;
  check("masked frame", 0);
  display.frame_info.ProtectedContentMaskedOut = FALSE;
  for (auto rotation : {DXGI_MODE_ROTATION_UNSPECIFIED, DXGI_MODE_ROTATION_ROTATE90, DXGI_MODE_ROTATION_ROTATE180, DXGI_MODE_ROTATION_ROTATE270}) {
    display.display_rotation = rotation;
    check("rotation", 0);
  }
  display.display_rotation = DXGI_MODE_ROTATION_IDENTITY;
  display.frame_info.TotalMetadataBufferSize = 0;
  check("no metadata", 0);
  display.frame_info.TotalMetadataBufferSize = 64;
  output.moves = {{{1, 1}, {20, 40, 90, 60}}};
  check("move and dirty", 2, {12, 11, 90, 68});
  output.dirty.clear();
  check("move only", 2, {20, 40, 90, 60});
  output.moves.push_back({{0, 0}, {55, 35, 100, 65}});
  check("overlapping moves", 2, {20, 35, 100, 65});
  output.moves.push_back({{0, 0}, {-1, 1, 4, 9}});
  check("invalid move", 2);
  output.moves.clear();
  check("empty metadata", 2);
  output.dirty = {{0, 0, 1, 1}, {99, 89, 100, 90}};
  check("full extent", 2);
  output.dirty = {{99, 89, 100, 90}};
  check("last pixel", 2, output.dirty.front());
  for (RECT invalid : std::vector<RECT>{{0,-1,5,5}, {10,0,10,90}, {0,0,101,90}, {0,0,99,91}, {65,20,35,55}, {4,4,6,4}}) {
    output.dirty = {{1, 1, 2, 2}, invalid};
    check("reject entire list", 2);
  }
  output.dirty.assign(128, {6, 4, 44, 12});
  output.moves.assign(64, {{0, 0}, {1, 2, 10, 11}});
  check("exact capacity", 2, {1, 2, 44, 12});
  output.dirty.push_back({1, 1, 2, 2});
  check("too many dirty rects", 2);
  output.moves.push_back({{0, 0}, {1, 2, 10, 11}});
  check("too many moves", 1);
  output.moves.clear();
  output.dirty = {{6, 4, 44, 12}};
  output.move_status = E_FAIL;
  check("move metadata unavailable", 1);
  output.move_status = DXGI_ERROR_ACCESS_LOST;
  check("lost before moves", 1, {}, true);
  output.move_status = S_OK;
  output.dirty_status = DXGI_ERROR_ACCESS_LOST;
  check("lost before dirty rects", 2, {}, true);
  output.dirty_status = E_FAIL;
  check("dirty metadata unavailable", 2);
  output.dirty_status = S_OK;
  check("resume updates", 2, output.dirty.front());
  const int ram = ram_checks();
  const int rotation = rotation_checks();
  std::cout << "regions=" << tested << " ram=" << ram << " rotation=" << rotation << "\npassed=" << tested + ram + rotation << '\n';
}
