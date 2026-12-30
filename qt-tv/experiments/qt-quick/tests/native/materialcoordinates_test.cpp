#include "../../materialcoordinates.h"
#include <QtTest>
#include <QQmlEngine>
#include <QQmlComponent>
#include <memory>

class CoordinatesTest:public QObject {
 Q_OBJECT
 static void matches(MaterialCoordinates &m,QQuickItem &item,QQuickItem &scene) {
  QVERIFY(m.valid());
  for(const QPointF uv:{QPointF(0,0),QPointF(1,0),QPointF(0,1),QPointF(1,1),QPointF(.25,.8)}) {
   auto got=m.origin()+m.xAxis()*uv.x()+m.yAxis()*uv.y();
   auto want=item.mapToItem(&scene,QPointF(uv.x()*item.width(),uv.y()*item.height()));
   QVERIFY2((got-QVector2D(want)).length()<.002,qPrintable(QString("got %1,%2 want %3,%4").arg(got.x()).arg(got.y()).arg(want.x()).arg(want.y())));
  }
 }
private slots:
 void anchoredResizeAndFocusScale() {
  QQuickItem scene,parent(&scene),item(&parent);parent.setPosition({200,120});parent.setSize({900,600});item.setSize({104,104});item.setPosition({398,248});
  MaterialCoordinates m(&item,&scene);matches(m,item,scene);QCOMPARE(m.origin(),QVector2D(598,368));
  item.setPosition({428,288});matches(m,item,scene);item.setScale(1.045);matches(m,item,scene);
  item.setSize({146,66});matches(m,item,scene);parent.setPosition({256,400});matches(m,item,scene);
 }
 void customTransformAndScrolling() {
  QQmlEngine engine;QQmlComponent component(&engine);
  component.setData(R"(import QtQuick
Item {width:1920;height:1080
 Item {objectName:"container";x:300;y:240;width:480;height:372
  transform:Scale {objectName:"custom";origin.x:40;origin.y:372;xScale:.25;yScale:.5}
  Item {objectName:"surface";x:18;y:30;width:146;height:66}
 }
})",QUrl());
  std::unique_ptr<QObject> root(component.create());QVERIFY2(root,qPrintable(component.errorString()));
  auto *scene=qobject_cast<QQuickItem*>(root.get()),*item=root->findChild<QQuickItem*>("surface"),*parent=root->findChild<QQuickItem*>("container");
  auto *scale=root->findChild<QObject*>("custom");QVERIFY(scale&&item&&parent);
  MaterialCoordinates m(item,scene);matches(m,*item,*scene);
  scale->setProperty("xScale",.73);scale->setProperty("yScale",.73);matches(m,*item,*scene);
  scale->setProperty("origin",QVariant::fromValue(QVector3D(200,200,0)));matches(m,*item,*scene);
  parent->setY(186);matches(m,*item,*scene);item->setScale(1.045);matches(m,*item,*scene);
 }
 void ancestorRotationAndReferenceTransform() {
  QQuickItem scene,parent(&scene),item(&parent);scene.setPosition({20,30});scene.setScale(.75);parent.setSize({600,400});parent.setPosition({200,300});item.setPosition({100,80});item.setSize({104,104});
  MaterialCoordinates m(&item,&scene);matches(m,item,scene);parent.setRotation(25);matches(m,item,scene);parent.setTransformOrigin(QQuickItem::BottomRight);matches(m,item,scene);
  const auto before=m.origin();scene.setScale(.5);scene.setRotation(15);QCOMPARE(m.origin(),before);matches(m,item,scene);
 }
 void reparentAndDisconnectOldAncestors() {
  QQuickItem scene,oldParent(&scene),newParent(&scene),item(&oldParent);oldParent.setPosition({20,30});newParent.setPosition({400,500});item.setSize({146,66});item.setPosition({10,15});
  MaterialCoordinates m(&item,&scene);item.setParentItem(&newParent);matches(m,item,scene);const auto revision=m.revision();oldParent.setX(500);QCOMPARE(m.revision(),revision);newParent.setX(450);matches(m,item,scene);
 }
 void disabledHiddenAndIdle() {
  QQuickItem scene,parent(&scene),item(&parent);item.setSize({146,66});MaterialCoordinates m(&item,&scene);matches(m,item,scene);
  const auto revision=m.revision();QTest::qWait(50);QCOMPARE(m.revision(),revision);
  m.setEnabled(false);QVERIFY(!m.valid());const auto disabled=m.revision();parent.setPosition({300,400});QCOMPARE(m.revision(),disabled);
  m.setEnabled(true);matches(m,item,scene);parent.setVisible(false);QVERIFY(!m.valid());parent.setX(500);parent.setVisible(true);matches(m,item,scene);
 }
 void itemAndSceneDestruction() {
  QObject owner;auto scene=std::make_unique<QQuickItem>();auto *item=new QQuickItem(scene.get());item->setSize({146,66});MaterialCoordinates m(item,scene.get(),&owner);QVERIFY(m.valid());scene.reset();QCoreApplication::processEvents();QVERIFY(!m.valid());
 }
};
QTEST_MAIN(CoordinatesTest)
#include "materialcoordinates_test.moc"
