#include "../../contentconverter.h"
#include <QtTest>
#include <QJsonArray>
class ContentTest:public QObject {
 Q_OBJECT
private slots:
 void parityWithUpstream() {
  const auto path = qEnvironmentVariable("HONGGUO_CONTENT_VECTORS");
  QFile f(path.isEmpty() ? QFINDTESTDATA("content_vectors.json") : path);
  QVERIFY(f.open(QIODevice::ReadOnly));const auto rows=QJsonDocument::fromJson(f.readAll()).array();QVERIFY(rows.size()>20);ContentConverter c;
  for(const auto &v:rows){auto row=v.toObject();QCOMPARE(c.text(row["raw"].toString()),row["expected"].toString());QCOMPARE(c.text(row["raw"].toString()),row["expected"].toString());}
 }
 void boundedFallback(){ContentConverter c;const QString longText(8193,QChar(0x53d1));QCOMPARE(c.text(longText),longText);QCOMPARE(c.text("https://example.com/a?q=123"),QString("https://example.com/a?q=123"));}
};
QTEST_GUILESS_MAIN(ContentTest)
#include "contentconverter_test.moc"
