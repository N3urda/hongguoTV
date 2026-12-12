#pragma once
#include <QObject>
#include <QPointer>
#include <QQuickItem>
#include <QVector2D>
#include <QList>

// Material textures use canvas coordinates, while each surface can be nested,
// scrolled and scaled. Observe geometry changes instead of polling every frame.
class MaterialCoordinates : public QObject {
 Q_OBJECT
 Q_PROPERTY(QVector2D origin READ origin NOTIFY mappingChanged)
 Q_PROPERTY(QVector2D xAxis READ xAxis NOTIFY mappingChanged)
 Q_PROPERTY(QVector2D yAxis READ yAxis NOTIFY mappingChanged)
 Q_PROPERTY(bool valid READ valid NOTIFY mappingChanged)
 Q_PROPERTY(bool enabled READ enabled WRITE setEnabled NOTIFY enabledChanged)
 Q_PROPERTY(quint64 revision READ revision NOTIFY mappingChanged)
public:
 MaterialCoordinates(QQuickItem *item,QQuickItem *scene,QObject *parent=nullptr);
 QQuickItem *item()const{return m_item;}
 QQuickItem *scene()const{return m_scene;}
 QVector2D origin()const{return m_origin;}
 QVector2D xAxis()const{return m_xAxis;}
 QVector2D yAxis()const{return m_yAxis;}
 bool valid()const{return m_valid;}
 bool enabled()const{return m_enabled;}
 quint64 revision()const{return m_revision;}
 void setEnabled(bool value);
signals:
 void mappingChanged();
 void enabledChanged();
private slots:
 void updateMapping();
 void rebuild();
 void queueRebuild();
private:
 bool eventFilter(QObject *object,QEvent *event) override;
 void clearWatches();
 void watch(QQuickItem *item);
 QPointer<QQuickItem> m_item,m_scene;
 QList<QMetaObject::Connection> m_connections;
 QList<QPointer<QObject>> m_watched;
 QVector2D m_origin,m_xAxis,m_yAxis;
 bool m_valid=false,m_enabled=true,m_rebuilding=false,m_queued=false;
 quint64 m_revision=0;
};
