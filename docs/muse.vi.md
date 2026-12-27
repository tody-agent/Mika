# Hướng dẫn sử dụng Meta Muse & Muse Connector

[English](muse.en.md) | [简体中文](muse.md) | Tiếng Việt

Mika tích hợp **Meta Muse** (`muse.ai`) theo mô hình **100% On-Device Serverless** — chạy trực tiếp trên điện thoại Android, không cần VPS, không cần server Python hay trình duyệt proxy ngoài. Bạn có thể dùng tài khoản Meta Muse (hỗ trợ xoay vòng nhiều tài khoản 1B token) làm model chat, tạo ảnh, tạo video cho Mika, đồng thời kết nối ngược **Meta Muse Custom Connector** qua MCP để điều khiển điện thoại từ xa.

---

## 1. Tải và cài đặt APK từ GitHub Releases

1. Mở trang [Releases](https://github.com/tody-agent/Mika/releases/latest) của kho lưu trữ `tody-agent/Mika`.
2. Tải tệp APK phù hợp (hầu hết điện thoại Android hiện đại dùng `arm64`; chọn `universal` nếu không chắc).
3. Tùy chọn: kiểm tra mã băm SHA-256 của APK đối chiếu với `SHA256SUMS-muse-ondevice.txt` trong ghi chú phát hành.
4. Cài đặt lên điện thoại Android 10+ (khuyến nghị Android 14+ nếu dùng điều khiển ứng dụng nền). Nếu gặp cảnh báo Google Play Protect hoặc Samsung Auto Blocker, xem [FAQ](faq.en.md#installing-and-getting-started).

---

## 2. Dùng Meta Muse làm model cho Mika (Chat, Ảnh & Video)

### Điểm truy cập trong Mika
- **Cài đặt › Mô hình › Nhà cung cấp › Đăng nhập bằng tài khoản › Meta Muse**
- Hoặc tìm từ khóa `muse` trong danh mục **Thêm nhà cung cấp** (hiển thị dưới bộ lọc **Tất cả**, **Trò chuyện**, **Hình ảnh**, và **Video**)
- Hoặc chọn trực tiếp **Meta Muse** trong mục gợi ý chưa kết nối ở trang **Mô hình hình ảnh** / **Mô hình video**

### Cách A: Đăng nhập trực tiếp trên điện thoại (WebView tự động lấy cookie)
1. Chọn **Đăng nhập muse.ai** trong bảng Meta Muse.
2. Đăng nhập tài khoản `muse.ai` ngay trên WebView nhúng.
3. Sau khi đăng nhập xong, Mika tự động đọc cookie `hatch_sess` và `hatch_native_auth_device` từ `CookieManager`, xác minh phiên và lưu mã hóa trên máy.
4. Muốn thêm nhiều tài khoản vào pool xoay vòng, mở trang chi tiết **Meta Muse** rồi bấm **Thêm tài khoản** (Mika tự xóa cookie WebView cũ của `muse.ai` trước mỗi lần đăng nhập mới).

### Cách B: Dán Cookie / JSON (nhập nhanh một hoặc nhiều tài khoản)
1. Đăng nhập `https://muse.ai` trên trình duyệt rồi mở DevTools hoặc tiện ích EditThisCookie.
2. Sao chép một trong các định dạng có chứa `hatch_sess` và `hatch_native_auth_device`:
   - Chuỗi header `Cookie` thô (mỗi tài khoản một dòng để nhập hàng loạt)
   - Đối tượng JSON (`{"hatch_sess": "...", "hatch_native_auth_device": "..."}`)
   - Mảng JSON xuất từ EditThisCookie
3. Trong bảng Meta Muse trên Mika, chuyển sang **Dán cookie / JSON**, dán dữ liệu rồi bấm **Xác minh & thêm**.

### Các model và tính năng hỗ trợ
| Vai trò | Model ID | Ghi chú |
| --- | --- | --- |
| Mô hình chính / Trò chuyện | `muse-spark-1.3`, `muse-chat` | Stream trực tiếp qua Hatch Noise WebSocket, hỗ trợ gọi công cụ giả lập (`MuseToolBridge`), tự động chuyển sang WebView dự phòng cho tài khoản CVM |
| Tạo / chỉnh sửa ảnh | `muse-image-2.0` | Chọn trong **Cài đặt › Mô hình › Mô hình hình ảnh** |
| Tạo video | `muse-video-2.0` | Chọn trong **Cài đặt › Mô hình › Mô hình video**, dùng chung pool tài khoản |

### Xoay vòng đa tài khoản 1B & tự động dự phòng
- Toàn bộ cookie phiên được mã hóa cục bộ trên điện thoại bằng cùng kho khóa với API Key.
- Mỗi cuộc trò chuyện bám cố định một tài khoản; cuộc trò chuyện mới xoay vòng qua các tài khoản đang khỏe (`MuseAccountPool`).
- **Xử lý giới hạn**: tài khoản bị giới hạn tốc độ chat sẽ tự nghỉ tạm thời; hết hạn mức video sẽ chỉ tạm nghỉ riêng tác vụ video mà không ảnh hưởng chat; phiên hết hạn (`401`) được đánh dấu để tự chuyển sang tài khoản kế tiếp.
- Mở **Cài đặt › Mô hình › Nhà cung cấp › Meta Muse** để xem trạng thái từng tài khoản, thêm/xóa tài khoản hoặc bấm **Kích hoạt lại tất cả**.

---

## 3. Điều khiển điện thoại từ xa qua Meta Muse Custom Connector (MCP)

Bạn có thể kết nối `muse.ai` ngược về Mika để giao việc cho điện thoại Android từ bất cứ đâu.

### Bước 1: Bật kết nối từ xa trong Mika
1. Mở **Cho AI dùng Mika** (dòng đầu tiên ở thanh bên hoặc trong **Cài đặt**).
2. Bật **Kết nối từ xa** bằng **Tailscale** (miễn phí, không cần server — chỉ cần đăng nhập và bật Funnel một lần) hoặc **Self-hosted gateway** của riêng bạn.
3. Chờ thẻ trên cùng chuyển sang trạng thái **Kết nối từ xa · Sẵn sàng**.

### Bước 2: Thiết lập Custom Connector trên `muse.ai`
1. Trong Mika, chọn **Kết nối AI mới** và cuộn xuống thẻ **Meta Muse Custom Connector**.
2. Trên `muse.ai`, mở **Settings → Connectors → Custom**, dán **URL máy chủ** (`https://….ts.net/mcp` hoặc `https://ten-mien-cua-ban/mcp`).
3. Chọn một trong các cách xác thực:
   - **OAuth 2.1 + PKCE S256 (khuyên dùng)**: sao chép **OAuth Client ID** cài sẵn (`mika-muse`). Khi trang cấp quyền của Mika mở ra, nhập mã 6 chữ số hiển thị ngay trên thẻ **Meta Muse Custom Connector** rồi bấm **Cho phép**.
   - **Bearer token**: sao chép **Bearer token (Secure store)** trên thẻ và lưu vào Secure store của Muse dưới dạng `Authorization: Bearer <token>`.
   - **Hướng dẫn một chạm**: bấm **Sao chép** ở mục **Thiết lập Muse một chạm** để lấy sẵn thông số cấu hình.

### Các công cụ MCP khả dụng
Sau khi kết nối, Meta Muse có thể gọi 3 công cụ MCP chuẩn của Mika (`mika_send`, `mika_read`, `mika_file`) để gửi yêu cầu, theo dõi tiến độ và trao đổi tệp. Các bước thanh toán, xác nhận nhạy cảm hoặc bàn giao thủ công vẫn luôn thực hiện trên điện thoại. Bạn có thể thu hồi quyền bất cứ lúc nào tại **Cho AI dùng Mika › AI đã kết nối**.

---

## 4. Kết hợp Chế độ Trợ năng trực tiếp & Model quyết định

- **Chế độ Trợ năng trực tiếp (không cần Gỡ lỗi không dây, Android 11+)**: mở **Cài đặt › Điều khiển điện thoại** và bật **Chế độ Trợ năng trực tiếp (không cần Gỡ lỗi không dây)** — hoặc bấm **Chỉ dùng Trợ năng (không cần Gỡ lỗi không dây)** ngay ở màn hình hướng dẫn ban đầu. Mika sẽ thao tác trực tiếp trên màn hình chính qua Trợ năng (`DirectAccessibilityScreen`) mà không cần ADB, Shizuku hay máy tính. Khi trợ lý không dây chưa sẵn sàng nhưng Trợ năng đang bật, Mika cũng tự động chuyển sang chế độ trực tiếp.
- **Ghép Meta Muse với Model quyết định**: truy cập nhanh tại **Cài đặt › Mô hình › Mô hình quyết định** (cũng tìm thấy qua thanh tìm kiếm cài đặt). Bạn có thể dùng **Meta Muse** làm mô hình Chính / Thị giác / Nhẹ và bật một Model quyết định nhanh (Gemini, OpenRouter hoặc NVIDIA NIM) để tăng tốc các bước giao diện đơn giản, chọn lộ trình và lọc thông báo. Nếu bạn đã thêm key OpenRouter hoặc NVIDIA NIM mà chưa có key Gemini, Mika sẽ tự chọn sẵn cấu hình và mượn key tương ứng ngay khi mở trang.

---

## 5. Khắc phục sự cố thường gặp

- **Lỗi `Muse workspace is not assigned (status=unavailable)`**: nghĩa là bạn đã đăng nhập được vào `muse.ai` nhưng Meta chưa cấp phát VM workspace cho tài khoản này. Hai nguyên nhân phổ biến nhất:
  1. **Giới hạn vùng địa lý (geo-gate)**: hiện Meta Muse chỉ mở cấp phát workspace ở các quốc gia được hỗ trợ (Mỹ, Singapore, Nhật Bản, Canada, Úc). Nếu truy cập từ Việt Nam, hãy bật VPN sang **Singapore / Nhật Bản / Mỹ** trước khi đăng nhập hoặc mở lại `muse.ai`.
  2. **Chưa hoàn tất kích hoạt lần đầu (`/access` → `/thread/new`)**: hãy hoàn thành bước đồng ý điều khoản, mã mời hoặc xác minh tuổi trên trang `muse.ai` bên trong WebView cho đến khi khung chat xuất hiện. Phiên bản mới giữ WebView mở, tự động thử mở `/thread/new` và chỉ đóng khi `/api/session` trả về `status=assigned` (bấm nút **Làm mới (↻)** ở góc trên bên phải sau khi bật VPN).
- **Tài khoản CVM hoặc lượt đầu hơi chậm**: tài khoản Confidential VM tự động chuyển sang kênh WebView ẩn (`MuseWebViewFallback`); nên giữ Mika ở nền trước khi xác minh lần đầu.
- **Lỗi hết phiên (`401`)**: bấm **Thêm tài khoản** để đăng nhập lại hoặc dán cookie mới xuất từ `muse.ai`.
- **OAuth callback bị từ chối**: kiểm tra Kết nối từ xa đã ở trạng thái **Sẵn sàng** và `client_id` đúng là `mika-muse` (Mika đã đăng ký sẵn 2 callback `https://muse.ai/api/hatch/oauth/callback` và `https://agent.meta.ai/api/hatch/oauth/callback`).
- **Tài liệu liên quan**: [Mô hình và đăng nhập](models.en.md), [Kết nối máy tính (MCP)](mcp.en.md), và [tài liệu kỹ thuật](dev/account-signin.md).
