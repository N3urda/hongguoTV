#pragma once

#include <QObject>
#include <QDir>
#include <QNetworkAccessManager>
#include <QPointer>
#include <QSaveFile>
#include <QVariantList>
#include <QVariantMap>
#include <memory>

class QNetworkReply;

class OfflineLibrary final : public QObject {
 Q_OBJECT
 Q_PROPERTY(QVariantList entries READ entries NOTIFY entriesChanged)
 Q_PROPERTY(QString activeKey READ activeKey NOTIFY transferChanged)
 Q_PROPERTY(double progress READ progress NOTIFY transferChanged)
public:
 explicit OfflineLibrary(const QString &root, QObject *parent = nullptr);
 QVariantList entries() const;
 QString activeKey() const { return key; }
 double progress() const;
 Q_INVOKABLE QVariantMap episode(const QString &series, int number) const;
 Q_INVOKABLE void download(const QVariantMap &item, int number, const QVariantMap &info, const QUrl &url);
 Q_INVOKABLE void cancel();
 Q_INVOKABLE bool remove(const QString &key);
 Q_INVOKABLE void refreshPositions() { emit entriesChanged(); }
 Q_INVOKABLE void savePosition(const QString &key, qint64 position, qint64 duration);
signals:
 void entriesChanged();
 void transferChanged();
 void finished(QString message);
private:
 static QString episodeKey(const QString &series, int number);
 QString filePath(const QString &id, const QString &suffix) const;
 bool persist(const QVariantMap &entry);
 void readBody();
 void stop(const QString &message);
 QDir directory;
 QHash<QString, QVariantMap> records;
 QNetworkAccessManager network;
 QPointer<QNetworkReply> reply;
 std::unique_ptr<QSaveFile> file;
 QVariantMap pending;
 QString key;
 qint64 total = 0, written = 0, sizeLimit = 0;
 bool checked = false;
};
