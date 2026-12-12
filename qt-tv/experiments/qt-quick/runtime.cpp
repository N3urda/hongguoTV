#include "runtime.h"
#include "materialcoordinates.h"
#include <QtConcurrent>
#include <atomic>

#include <QStandardPaths>
#include <QDir>
#include <QJsonDocument>
#include <QJsonObject>
#include <QNetworkReply>
#include <QUrlQuery>
#include <QFile>
#include <QRegularExpression>
#include <QTimer>
#include <QThread>
#include <QVideoSink>
#include <QVideoFrame>
#include <QSslSocket>
#include <QCoreApplication>
#include <QJSValue>
#include <QJsonArray>
#include <QSet>
#ifdef Q_OS_ANDROID
#include <QJniObject>
#include <QCoreApplication>
#endif


static std::unique_ptr<QSettings> runtimeSettings() {
#if defined(HONGGUO_ENABLE_PROBE) && !defined(Q_OS_ANDROID)
 const auto isolated=qEnvironmentVariable("HONGGUO_QT_TEST_SETTINGS");
 if(!isolated.isEmpty()){QDir().mkpath(isolated);return std::make_unique<QSettings>(isolated+"/runtime.ini",QSettings::IniFormat);}
#endif
 return std::make_unique<QSettings>("HongguoTV","QtInterface");
}

namespace {
struct LicenseEntry {
 const char *id;
 const char *name;
 const char *terms;
 QStringList resources;
 bool n3Only = false;
};
const QList<LicenseEntry> &licenseEntries() {
 static const QList<LicenseEntry> entries = {
  {"qt", "Qt 6", "LGPL-3.0", {":/licenses/Qt-LGPL-3.0.txt", ":/licenses/GPL-3.0-only.txt"}},
#ifdef Q_OS_ANDROID
  {"ffmpeg", "FFmpeg", "LGPL-2.1 或更新版本", {":/licenses/FFmpeg-LGPL-2.1.txt"}},
  {"openssl", "OpenSSL", "Apache-2.0", {":/qt/qml/HongguoTrial/assets/android-openssl-license.txt"}},
#endif
  {"opencc", "OpenCC 字典", "Apache-2.0", {":/chinese-content/NOTICE", ":/chinese-content/LICENSE"}},
  {"gtcrn", "GTCRN", "MIT", {":/audio/gtcrn-license.txt"}},
  {"sonic", "Sonic", "Apache-2.0", {":/licenses/Sonic-Apache-2.0.txt"}},
  {"lucide", "Lucide / Feather 图标", "ISC / MIT", {":/qt/qml/HongguoTrial/assets/sidebar-lucide-license.txt", ":/licenses/Feather-MIT.txt"}},
  {"n3", "N3urda/hongguoTV", "GPL-3.0", {":/licenses/GPL-3.0-only.txt"}, true},
 };
 return entries;
}
}

QVariantList Runtime::thirdPartyLicenses() const {
 QVariantList result;
 for (const auto &entry : licenseEntries()) {
  if (entry.n3Only && !n3Edition()) continue;
  result.append(QVariantMap{{"id", QString::fromLatin1(entry.id)},
   {"name", QString::fromUtf8(entry.name)}, {"terms", QString::fromUtf8(entry.terms)}});
 }
 return result;
}

QString Runtime::licenseDocument(const QString &id) const {
 for (const auto &entry : licenseEntries()) {
  if (id != QLatin1String(entry.id) || (entry.n3Only && !n3Edition())) continue;
  QStringList parts;
  for (const auto &path : entry.resources) {
   QFile file(path);
   if (!file.open(QIODevice::ReadOnly)) return {};
   const auto text = file.readAll();
   if (text.isEmpty()) return {};
   parts.append(QString::fromUtf8(text));
  }
  return parts.join(QStringLiteral("\n\n"));
 }
 return {};
}

Runtime::Runtime(QObject *parent):QObject(parent),settings(runtimeSettings()) {
 const auto offlineRoot = QFileInfo(settings->fileName()).isAbsolute() && !qEnvironmentVariable("HONGGUO_QT_TEST_SETTINGS").isEmpty() && probeEnabled() && desktop()
  ? QFileInfo(settings->fileName()).absolutePath() : QStandardPaths::writableLocation(QStandardPaths::AppDataLocation);
 m_offline = new OfflineLibrary(QDir(offlineRoot).filePath("offline-v1"), this);
 m_animationClock.start();
 m_catalogParser.setMaxThreadCount(1);
 m_catalogParser.setThreadPriority(QThread::LowPriority);
 m_catalogParser.setExpiryTimeout(15000);
 connect(&startup,&QFutureWatcher<QVariantMap>::finished,this,[this]{
  const auto result=startup.result();base=result.value("url").toString();error=result.value("error").toString();

  emit startupChanged();
 });
}
bool Runtime::windowedInput() const {
#ifdef Q_OS_ANDROID
 static const bool windowed = [] {
  const QJniObject context(QNativeInterface::QAndroidApplication::context().object());
  const auto manager = context.callObjectMethod("getPackageManager", "()Landroid/content/pm/PackageManager;");
  const auto brand = QJniObject::getStaticObjectField("android/os/Build", "BRAND", "Ljava/lang/String;").toString();
  const auto manufacturer = QJniObject::getStaticObjectField("android/os/Build", "MANUFACTURER", "Ljava/lang/String;").toString();
  const auto device = QJniObject::getStaticObjectField("android/os/Build", "DEVICE", "Ljava/lang/String;").toString();
  if (brand.contains("pico", Qt::CaseInsensitive) || manufacturer.contains("pico", Qt::CaseInsensitive) ||
      device == "swan") return true;
  return manager.isValid() && !manager.callMethod<jboolean>("hasSystemFeature",
    "(Ljava/lang/String;)Z", QJniObject::fromString("android.software.leanback").object());
 }();
 return windowed;
#else
 return true;
#endif
}

void Runtime::start() {
 if(startup.isRunning()||ready())return;
 error.clear();emit startupChanged();
#ifdef HONGGUO_ENABLE_PROBE
 const auto external=qEnvironmentVariable("HONGGUO_QT_SERVICE");
 if(!external.isEmpty()){base=external;emit startupChanged();return;}
#endif
#ifdef HONGGUO_N3_BRIDGE
 const QJniObject context(QNativeInterface::QAndroidApplication::context().object());
 const auto files=context.callObjectMethod("getFilesDir","()Ljava/io/File;");
 const auto data=files.callObjectMethod("getAbsolutePath","()Ljava/lang/String;").toString()+"/core";
 startup.setFuture(QtConcurrent::run([data]()->QVariantMap {
  const auto argument=QJniObject::fromString(data);
  const auto url=QJniObject::callStaticObjectMethod("com/hongguotv/qtbridge/QtBackend","start",
    "(Ljava/lang/String;)Ljava/lang/String;",argument.object<jstring>()).toString();
  if(url.isEmpty())return {{"error","本机服务启动失败"}};
  return {{"url",url}};
 }));
#else
 error="请连接开发服务";
 emit startupChanged();
#endif
}
namespace {
struct WireResponse {
 QVariantMap data;
 QString error;
};

WireResponse decodeResponse(const QByteArray &bytes,bool networkError,int status) {
 QJsonParseError parse;
 const auto value=QJsonDocument::fromJson(bytes,&parse).object();
 QString failure;
 if(networkError||value.value("ok").toBool(true)==false)
  failure=value.value("message").toString(
   status==401 && value.value("error").toString()==QStringLiteral("请先登录红果账号")
    ? QStringLiteral("请先登录红果账号")
    : QStringLiteral("服务暂时不可用，请稍后重试"));
 else if(parse.error!=QJsonParseError::NoError)failure=QStringLiteral("服务返回了无法识别的内容");
 const auto data=value.value("data").isObject()?value.value("data").toObject():value;
 return {data.toVariantMap(),failure};
}

bool isCatalogRead(const QString &path) {
 return path.startsWith(QLatin1String("/api/v1/lists/"))
     || path==QLatin1String("/api/v1/category") || path==QLatin1String("/api/v1/library");
}
}

int Runtime::request(QString path,QVariantMap query,QVariantMap body,QString method,QObject *owner) {
 const int id=++nextId;QUrl url=QUrl(base).resolved(QUrl(path));QUrlQuery args;
#ifdef HONGGUO_N3_BRIDGE
 url=QUrl(base);
 url.setPath(url.path()+path);
#endif
 for(auto it=query.cbegin();it!=query.cend();++it)args.addQueryItem(it.key(),it.value().toString());
 url.setQuery(args);QNetworkRequest req(url);req.setTransferTimeout(45000);
 req.setHeader(QNetworkRequest::ContentTypeHeader,"application/json");
 const auto bytes=QJsonDocument(QJsonObject::fromVariantMap(body)).toJson(QJsonDocument::Compact);
 auto *reply=method=="GET"?network.get(req):network.sendCustomRequest(req,method.toUtf8(),bytes);
 if(owner)connect(owner,&QObject::destroyed,reply,[reply]{reply->setProperty("cancelled",true);reply->abort();});
 QTimer::singleShot(45000,reply,[reply]{if(!reply->isFinished())reply->abort();});
 const bool parseOffThread=method==QLatin1String("GET") && isCatalogRead(path);
 connect(reply,&QNetworkReply::finished,this,[this,reply,id,parseOffThread,owner=QPointer<QObject>(owner),scoped=owner!=nullptr]{
  const bool cancelled=reply->property("cancelled").toBool() || (scoped && owner.isNull());
  reply->deleteLater();
  if(cancelled){emit response(id,{},QStringLiteral("__cancelled__"));return;}
  auto bytes=reply->readAll();
  const bool networkError=reply->error()!=QNetworkReply::NoError;
  const int httpStatus=reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
  // One low-priority worker and a bounded queue. Small responses and playback
  // control stay on the fast path, independent of any catalog work.
  if(!parseOffThread || bytes.size()<16*1024 || m_catalogParses>=3) {
   const auto result=decodeResponse(bytes,networkError,httpStatus);
   emit response(id,result.data,result.error);
   return;
  }
  ++m_catalogParses;
  if(probeEnabled())++m_catalogParseJobs;
  auto *watcher=new QFutureWatcher<WireResponse>(this);
  const auto retired=std::make_shared<std::atomic_bool>(false);
  if(owner) connect(owner,&QObject::destroyed,watcher,[retired]{retired->store(true);});
  connect(watcher,&QFutureWatcher<WireResponse>::finished,this,[this,watcher,owner,scoped,id]{
   --m_catalogParses;
   watcher->deleteLater();
   if(scoped && owner.isNull()){emit response(id,{},QStringLiteral("__cancelled__"));return;}
   const auto result=watcher->result();
   emit response(id,result.data,result.error);
  });
  watcher->setFuture(QtConcurrent::run(&m_catalogParser,[bytes=std::move(bytes),retired,networkError,httpStatus]{
   if(retired->load())return WireResponse{};
   return decodeResponse(bytes,networkError,httpStatus);
  }));
 });
 return id;
}

QString Runtime::translate(QString text, QString language) {
 if(language=="zh-CN"||text.isEmpty())return text;
 if(language=="ja")language="ja-JP";
 struct Rule {QRegularExpression expression;QStringList names;QString value;};
 struct Dictionary {QHash<QString,QString> exact;QList<Rule> rules;};
 static QHash<QString,Dictionary> dictionaries;
 if(!dictionaries.contains(language)) {
  auto read=[](QString name){QFile f(":/qt/qml/HongguoTrial/assets/"+name+".json");if(!f.open(QIODevice::ReadOnly))return QJsonObject{};return QJsonDocument::fromJson(f.readAll()).object();};
  const auto source=read("zh-CN"),target=read(language);Dictionary d;
  const QRegularExpression token("\\{([a-zA-Z0-9_]+)\\}");
  for(auto it=source.begin();it!=source.end();++it) {
   if(!it.value().isString()||!target.value(it.key()).isString())continue;
   const auto original=it.value().toString(),translated=target.value(it.key()).toString();
   if(!d.exact.contains(original))d.exact.insert(original,translated);
   auto matches=token.globalMatch(original);int offset=0;QString pattern="^";QStringList names;
   while(matches.hasNext()){const auto m=matches.next();pattern+=QRegularExpression::escape(original.mid(offset,m.capturedStart()-offset))+"(.+?)";names<<m.captured(1);offset=m.capturedEnd();}
   if(!names.isEmpty()){pattern+=QRegularExpression::escape(original.mid(offset))+"$";d.rules.append({QRegularExpression(pattern),names,translated});}
  }
  std::sort(d.rules.begin(),d.rules.end(),[](const Rule&a,const Rule&b){return a.expression.pattern().size()>b.expression.pattern().size();});dictionaries.insert(language,d);
 }
 const auto &d=dictionaries[language];const auto it=d.exact.constFind(text);if(it!=d.exact.cend())return *it;
 for(const auto &r:d.rules){const auto m=r.expression.match(text);if(m.hasMatch()){auto translated=r.value;for(int i=0;i<r.names.size();++i)translated.replace("{"+r.names[i]+"}",m.captured(i+1));return language=="zh-TW" ? contentConverter.text(translated) : translated;}}
 return language=="zh-TW" ? contentConverter.text(text) : text;
}

QSize Runtime::videoPresentationSize(QObject *sink) {
 const auto *video=qobject_cast<QVideoSink *>(sink); if(!video)return {};
 const auto frame=video->videoFrame();if(!frame.isValid())return {};
 auto size=frame.size(); const auto rotation=frame.rotation();
 if(rotation==QtVideo::Rotation::Clockwise90||rotation==QtVideo::Rotation::Clockwise270)size.transpose();
 return size;
}
bool Runtime::tlsAvailable() const { return QSslSocket::supportsSsl(); }

void Runtime::setKeepAwake(bool enabled) {
#ifdef Q_OS_ANDROID
 const QJniObject activity(QNativeInterface::QAndroidApplication::context().object());
 QNativeInterface::QAndroidApplication::runOnAndroidMainThread([activity,enabled] {
  const auto window=activity.callObjectMethod("getWindow","()Landroid/view/Window;");
  if(window.isValid())window.callMethod<void>(enabled?"addFlags":"clearFlags","(I)V",jint(128));
 });
#else
 Q_UNUSED(enabled);
#endif
}

bool Runtime::picoCinema() const {
#ifdef HONGGUO_PICO_SPATIAL
 const QJniObject activity(QNativeInterface::QAndroidApplication::context().object());
 return activity.isValid() && activity.callMethod<jboolean>("cinemaAvailable");
#else
 return false;
#endif
}
void Runtime::launchPicoCinema(const QString &data) {
#ifdef HONGGUO_PICO_SPATIAL
 const QJniObject activity(QNativeInterface::QAndroidApplication::context().object());
 QNativeInterface::QAndroidApplication::runOnAndroidMainThread([activity, data] {
  activity.callMethod<void>("launchCinema", "(Ljava/lang/String;)V", QJniObject::fromString(data).object());
 });
#else
 Q_UNUSED(data);
#endif
}
QString Runtime::takePicoCinemaResult() {
#ifdef HONGGUO_PICO_SPATIAL
 const QJniObject activity(QNativeInterface::QAndroidApplication::context().object());
 return activity.callObjectMethod("takeCinemaResult", "()Ljava/lang/String;").toString();
#else
 return {};
#endif
}

QVariant Runtime::preference(QString key, QVariant fallback) {
 auto value=settings->value(key,fallback);
 // INI-backed QSettings reloads plain numbers/bools as strings. Preserve the
 // caller's schema so QML strict equality and false values survive a restart.
 const auto type=fallback.metaType();
 if(type==QMetaType::fromType<bool>())return value.toBool();
 if(type==QMetaType::fromType<double>())return value.toDouble();
 if(type==QMetaType::fromType<int>())return value.toInt();
 return value;
}

void Runtime::setPreference(QString key,QVariant value) {
 if(value.metaType()==QMetaType::fromType<QJSValue>())value=value.value<QJSValue>().toVariant();
 settings->setValue(key,value);
 emit preferenceChanged();
}
QString Runtime::version() const {return QCoreApplication::applicationVersion();}

QObject *Runtime::trackMaterialCoordinates(QQuickItem *item,QQuickItem *scene,QObject *owner) {
 return new MaterialCoordinates(item,scene,owner ? owner : this);
}
