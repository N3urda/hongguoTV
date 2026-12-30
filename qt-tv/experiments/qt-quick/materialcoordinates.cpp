#include "materialcoordinates.h"
#include <QEvent>
#include <QQmlListReference>
#include <QMetaProperty>
#include <QSet>

MaterialCoordinates::MaterialCoordinates(QQuickItem *item,QQuickItem *scene,QObject *parent)
 :QObject(parent),m_item(item),m_scene(scene) {
 if(item) {
  connect(item,&QQuickItem::visibleChanged,this,&MaterialCoordinates::rebuild);
  connect(item,&QQuickItem::parentChanged,this,&MaterialCoordinates::rebuild);
  connect(item,&QObject::destroyed,this,&MaterialCoordinates::queueRebuild);
 }
 if(scene)connect(scene,&QObject::destroyed,this,&MaterialCoordinates::queueRebuild);
 rebuild();
}
void MaterialCoordinates::setEnabled(bool value) {
 if(value==m_enabled)return;
 m_enabled=value;rebuild();emit enabledChanged();
}
void MaterialCoordinates::clearWatches() {
 for(const auto &c:m_connections)disconnect(c);
 m_connections.clear();
 for(const auto &o:m_watched)if(o)o->removeEventFilter(this);
 m_watched.clear();
}
void MaterialCoordinates::watch(QQuickItem *item) {
 m_watched.append(item);item->installEventFilter(this);
 m_connections.append(connect(item,&QQuickItem::xChanged,this,&MaterialCoordinates::updateMapping));
 m_connections.append(connect(item,&QQuickItem::yChanged,this,&MaterialCoordinates::updateMapping));
 m_connections.append(connect(item,&QQuickItem::widthChanged,this,&MaterialCoordinates::updateMapping));
 m_connections.append(connect(item,&QQuickItem::heightChanged,this,&MaterialCoordinates::updateMapping));
 m_connections.append(connect(item,&QQuickItem::scaleChanged,this,&MaterialCoordinates::updateMapping));
 m_connections.append(connect(item,&QQuickItem::rotationChanged,this,&MaterialCoordinates::updateMapping));
 m_connections.append(connect(item,&QQuickItem::transformOriginChanged,this,&MaterialCoordinates::updateMapping));
 if(item!=m_item)m_connections.append(connect(item,&QQuickItem::parentChanged,this,&MaterialCoordinates::rebuild));
 // Transform lists in this UI are declared once, but their Scale/Rotation
 // properties animate. Subscribe to their actual NOTIFY signals, too.
 const auto slot=metaObject()->method(metaObject()->indexOfSlot("updateMapping()"));
 QQmlListReference transforms(item,"transform");
 for(qsizetype i=0;i<transforms.count();++i) {
  auto *t=transforms.at(i);if(!t)continue;
  QSet<int> connected;
  for(int j=0;j<t->metaObject()->propertyCount();++j) {
   const auto property=t->metaObject()->property(j);
   if(property.hasNotifySignal() && !connected.contains(property.notifySignalIndex())) {
    connected.insert(property.notifySignalIndex());
    m_connections.append(connect(t,property.notifySignal(),this,slot));
   }
  }
  m_connections.append(connect(t,&QObject::destroyed,this,&MaterialCoordinates::queueRebuild));
 }
}
void MaterialCoordinates::rebuild() {
 if(m_rebuilding)return;
 m_rebuilding=true;clearWatches();
 if(m_enabled && m_item && m_scene && m_item->isVisible()) {
  for(auto *item=m_item.data();item && item!=m_scene;item=item->parentItem())watch(item);
 }
 m_rebuilding=false;updateMapping();
}
void MaterialCoordinates::queueRebuild() {
 if(m_queued)return;
 m_queued=true;
 QMetaObject::invokeMethod(this,[this]{m_queued=false;rebuild();},Qt::QueuedConnection);
}
bool MaterialCoordinates::eventFilter(QObject *object,QEvent *event) {
 if(event->type()==QEvent::ChildAdded || event->type()==QEvent::ChildRemoved)queueRebuild();
 return QObject::eventFilter(object,event);
}
void MaterialCoordinates::updateMapping() {
 bool valid=m_enabled && m_item && m_scene && m_item->isVisible();
 if(valid) {
  auto *parent=m_item.data();while(parent && parent!=m_scene)parent=parent->parentItem();
  valid=parent==m_scene;
 }
 QVector2D origin,xAxis,yAxis;
 if(valid) {
  const auto p=m_item->mapToItem(m_scene,QPointF(0,0));
  origin=QVector2D(p);
  xAxis=QVector2D(m_item->mapToItem(m_scene,QPointF(m_item->width(),0))-p);
  yAxis=QVector2D(m_item->mapToItem(m_scene,QPointF(0,m_item->height()))-p);
 }
 if(valid!=m_valid || origin!=m_origin || xAxis!=m_xAxis || yAxis!=m_yAxis) {
  m_valid=valid;m_origin=origin;m_xAxis=xAxis;m_yAxis=yAxis;++m_revision;emit mappingChanged();
 }
}
