#include "offlinelibrary.h"
#include <QCryptographicHash>
#include <QJsonDocument>
#include <QJsonObject>
#include <QNetworkReply>
#include <QNetworkRequest>
#include <QStorageInfo>
#include <QUrl>
#include <algorithm>

namespace {
constexpr qint64 MiB = 1024 * 1024;
constexpr qint64 libraryLimit = 2048 * MiB;
constexpr qint64 episodeLimit = 256 * MiB;
constexpr qint64 reserve = 128 * MiB;
}

OfflineLibrary::OfflineLibrary(const QString &root, QObject *parent) : QObject(parent), directory(root) {
 directory.mkpath(".");
 for (const auto &name : directory.entryList({"*.json"}, QDir::Files | QDir::NoSymLinks)) {
  QFile meta(directory.filePath(name));
  if (!meta.open(QIODevice::ReadOnly) || meta.size() > 16384) continue;
  auto row = QJsonDocument::fromJson(meta.readAll()).object().toVariantMap();
  const auto id = episodeKey(row.value("series_id").toString(), row.value("offline_episode").toInt());
  const auto size = row.value("offline_bytes").toLongLong();
  if (id.isEmpty() || name != id + ".json" || size <= 0 || QFileInfo(filePath(id, ".mp4")).size() != size) continue;
  row.insert("offline_key", id);
  records.insert(id, row);
 }
}

QString OfflineLibrary::episodeKey(const QString &series, int number) {
 if (series.isEmpty() || series.size() > 128 || number < 1 || number > 100000) return {};
 return QString::fromLatin1(QCryptographicHash::hash((series + ":" + QString::number(number)).toUtf8(), QCryptographicHash::Sha256).toHex());
}

QString OfflineLibrary::filePath(const QString &id, const QString &suffix) const { return directory.absoluteFilePath(id + suffix); }
double OfflineLibrary::progress() const { return total > 0 ? double(written) / total : -1; }

QVariantList OfflineLibrary::entries() const {
 auto sorted = records.values();
 std::sort(sorted.begin(), sorted.end(), [](const QVariantMap &a, const QVariantMap &b) {
  const auto title = QString::compare(a.value("title").toString(), b.value("title").toString());
  if (title != 0) return title < 0;
  const auto series = QString::compare(a.value("series_id").toString(), b.value("series_id").toString());
  return series == 0 ? a.value("offline_episode").toInt() < b.value("offline_episode").toInt() : series < 0;
 });
 QVariantList result;
 for (const auto &row : sorted) result.append(row);
 return result;
}

QVariantMap OfflineLibrary::episode(const QString &series, int number) const {
 const auto id = episodeKey(series, number);
 auto row = records.value(id);
 if (row.isEmpty() || QFileInfo(filePath(id, ".mp4")).size() != row.value("offline_bytes").toLongLong()) return {};
 row.insert("offline_url", QUrl::fromLocalFile(filePath(id, ".mp4")).toString());
 return row;
}

bool OfflineLibrary::persist(const QVariantMap &row) {
 QSaveFile meta(filePath(row.value("offline_key").toString(), ".json"));
 const auto bytes = QJsonDocument::fromVariant(row).toJson(QJsonDocument::Compact);
 return meta.open(QIODevice::WriteOnly) && meta.write(bytes) == bytes.size() && meta.commit();
}

void OfflineLibrary::download(const QVariantMap &item, int number, const QVariantMap &info, const QUrl &url) {
 const auto id = episodeKey(item.value("series_id").toString(), number);
 if (id.isEmpty() || !url.isValid() || !url.userInfo().isEmpty() ||
     (url.scheme() != "http" && url.scheme() != "https") || url.host().isEmpty() ||
     info.value("drm").toBool() || info.value("encrypted").toBool() ||
     !info.value("downloadable", true).toBool()) {
  emit finished(tr("该片源不支持离线下载")); return;
 }
 if (reply) { emit finished(tr("请等待当前下载完成")); return; }
 if (!episode(item.value("series_id").toString(), number).isEmpty()) { emit finished(tr("这一集已下载")); return; }
 qint64 used = 0;
 for (const auto &name : directory.entryList({"*.mp4"}, QDir::Files | QDir::NoSymLinks))
  used += QFileInfo(directory.filePath(name)).size();
 const auto storage = QStorageInfo(directory.absolutePath());
 const auto free = storage.isValid() ? storage.bytesAvailable() - reserve : qint64(0);
 sizeLimit = std::min({episodeLimit, libraryLimit - used, free});
 if (sizeLimit <= 0) { emit finished(tr("存储空间不足，请删除部分下载")); return; }

 file = std::make_unique<QSaveFile>(filePath(id, ".mp4"));
 if (!file->open(QIODevice::WriteOnly)) { file.reset(); emit finished(tr("无法写入下载文件")); return; }
 key = id;
 checked = false;
 written = total = 0;
 pending = {
  {"offline_key", id}, {"offline_episode", number},
  {"series_id", item.value("series_id").toString()}, {"title", item.value("title").toString().left(256)},
  {"episode_count", std::max(number, item.value("episode_count").toInt())},
  {"offline_quality", info.value("quality").toString().left(32)},
  {"video_width", info.value("video_width").toInt()}, {"video_height", info.value("video_height").toInt()}
 };
 QNetworkRequest request(url);
 request.setTransferTimeout(30000);
 request.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::SameOriginRedirectPolicy);
 auto *transfer = network.get(request);
 reply = transfer;
 transfer->setReadBufferSize(512 * 1024);
 connect(transfer, &QNetworkReply::readyRead, this, &OfflineLibrary::readBody);
 connect(transfer, &QNetworkReply::finished, this, [this, transfer] {
  readBody();
  if (reply != transfer) return;
  if (transfer->error() != QNetworkReply::NoError || !checked || written < 16 || (total > 0 && written != total)) {
   stop(tr("下载未完成，请重试")); return;
  }
  pending.insert("offline_bytes", written);
  if (!file->commit()) { stop(tr("无法保存下载文件")); return; }
  if (!persist(pending)) {
   QFile::remove(filePath(key, ".mp4"));
   stop(tr("无法保存下载记录")); return;
  }
  records.insert(key, pending);
  emit entriesChanged();
  stop(tr("下载完成"));
 });
 emit transferChanged();
}

void OfflineLibrary::readBody() {
 if (!reply) return;
 const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
 if (status && status != 200) { stop(tr("当前片源无法完整下载")); return; }
 if (!checked) {
  if (reply->bytesAvailable() < 12) return;
  if (reply->peek(12).mid(4, 4) != "ftyp") {
   stop(tr("仅支持可直接离线播放的 MP4 片源")); return;
  }
  total = reply->header(QNetworkRequest::ContentLengthHeader).toLongLong();
  if (total > sizeLimit) { stop(tr("该集太大或存储空间不足")); return; }
  checked = true;
 }
 const auto bytes = reply->readAll();
 if (written + bytes.size() > sizeLimit) { stop(tr("该集太大或存储空间不足")); return; }
 if (file->write(bytes) != bytes.size()) { stop(tr("下载写入失败，请检查存储空间")); return; }
 const auto previous = total > 0 ? (written * 100) / total : -1;
 written += bytes.size();
 if (total > 0 && previous != (written * 100) / total) emit transferChanged();
}

void OfflineLibrary::stop(const QString &message) {
 if (reply) {
  auto *transfer = reply.data();
  reply.clear();
  disconnect(transfer, nullptr, this, nullptr);
  if (!transfer->isFinished()) transfer->abort();
  transfer->deleteLater();
 }
 file.reset();
 key.clear();
 pending.clear();
 total = written = 0;
 emit transferChanged();
 emit finished(message);
}

void OfflineLibrary::cancel() { if (reply) stop(tr("已取消下载")); }

bool OfflineLibrary::remove(const QString &id) {
 if (!records.contains(id)) return false;
 if (!QFile::remove(filePath(id, ".mp4")) && QFile::exists(filePath(id, ".mp4"))) return false;
 QFile::remove(filePath(id, ".json"));
 records.remove(id);
 emit entriesChanged();
 return true;
}

void OfflineLibrary::savePosition(const QString &id, qint64 position, qint64 duration) {
 auto it = records.find(id);
 if (it == records.end() || duration <= 0) return;
 auto row = *it;
 row.insert("offline_position", position >= duration - 1500 ? 0 : std::clamp(position, qint64(0), duration));
 row.insert("offline_duration", duration);
 if (row == *it || !persist(row)) return;
 *it = row;
}
