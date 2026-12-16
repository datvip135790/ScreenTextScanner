# ScreenTextScanner (Android)

Ứng dụng Android tự động quét chữ trên màn hình, tự động vuốt sang trang tiếp theo và xuất toàn bộ nội dung ra file `.txt`.

## Tính năng chính

- **Logo nổi trên màn hình**: Mở bất kỳ app nào, chạm vào logo nổi để bắt đầu quét; chạm lại lần nữa để dừng và xuất `.txt`.
- **Tự động vuốt trang & tự dừng ở trang cuối**: Quét xong màn 1 sẽ tự động vuốt sang màn 2 (hỗ trợ vuốt phải, vuốt trái, hoặc cuộn xuống). Khi màn hình không còn thay đổi (không vuốt được nữa), tool tự động dừng và lưu kết quả.
- **Tùy chọn quét vùng cố định do bạn tự căn chỉnh**:
  - Bật trong app hoặc **nhấn giữ logo nổi** ngay trên app mục tiêu → chọn **Căn chỉnh vùng quét**.
  - Kéo 4 góc để phóng to/thu nhỏ khung, kéo giữa khung để di chuyển, rồi bấm **Lưu vùng này**.
  - Tất cả các màn hình vuốt sang sau đó đều chỉ quét đúng trong vùng đã căn chỉnh.
- **2 chế độ quét chữ**:
  - **OCR (mặc định - Google ML Kit offline)**: Đọc chữ trên mọi ứng dụng kể cả ảnh, PDF, truyện, web.
  - **Accessibility**: Đọc trực tiếp chữ từ giao diện hệ thống (nhanh, chuẩn xác với app đọc văn bản).
- **Xuất file `.txt`**: Tự động lưu vào `Documents/ScreenTextScanner/scan_yyyyMMdd_HHmmss.txt` và lưu lịch sử trong app để xem, sao chép hoặc chia sẻ.

## Yêu cầu hệ thống

- Android 11 trở lên (API 30+), để chụp màn hình mượt mà qua `AccessibilityService` mà không cần xác nhận popup mỗi lần chạy.

## Cách build ra file `.apk`

### Cách 1: Build bằng Android Studio (nhanh nhất)
1. Mở **Android Studio** → **Open** → chọn thư mục `ScreenTextScanner`.
2. Đợi Gradle sync xong.
3. Chọn menu **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
4. Cài file `app/build/outputs/apk/debug/app-debug.apk` lên điện thoại (hoặc chạy `adb install app/build/outputs/apk/debug/app-debug.apk`).

### Cách 2: Build tự động trên GitHub (không cần cài Android Studio)
1. Đẩy thư mục dự án này lên 1 repository GitHub.
2. Vào tab **Actions** → workflow **Build Android Debug APK** sẽ tự chạy và tạo sẵn artifact `ScreenTextScanner-debug-apk` để tải file `.apk` về cài trực tiếp lên điện thoại.
