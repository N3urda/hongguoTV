#pragma once
#include <QByteArray>
#include <QCache>
#include <QFile>
#include <QJsonDocument>
#include <QJsonObject>
#include <QCryptographicHash>
#include <QtEndian>
#include <functional>

// Read the same bundled, versioned OpenCC trie as the upstream web client.
// Display only: never replace stored titles, IDs, queries or network payloads.
class ContentConverter {
    struct Table {quint32 offset=0,length=0;};
    struct Tree {Table starts,terminal,edges;};
    struct Match {quint32 id=0;qsizetype end=0;};
    QByteArray bytes;
    QHash<QString,Tree> trees;
    Table offsets,units;
    bool attempted=false,valid=false;
    QCache<QString,QString> cache{256*1024};
    quint32 u32(Table t,quint32 i) const {return qFromLittleEndian<quint32>(bytes.constData()+t.offset+4*i);}
    quint16 u16(Table t,quint32 i) const {return qFromLittleEndian<quint16>(bytes.constData()+t.offset+2*i);}
    bool table(const QJsonObject &o,int width,Table &t) {
        const double off=o.value("offset").toDouble(-1),len=o.value("length").toDouble(-1);
        if(off<16 || len<1 || off!=quint32(off) || len!=quint32(len) || quint64(off)+quint64(len)*width>quint64(bytes.size()) || quint32(off)%width)return false;
        t={quint32(off),quint32(len)};return true;
    }
    bool load() {
        attempted=true;
        QFile f(":/chinese-content/s2twp.bin"),j(":/chinese-content/index.json");
        if(!f.open(QIODevice::ReadOnly)||!j.open(QIODevice::ReadOnly))return false;
        bytes=f.readAll();const auto index=QJsonDocument::fromJson(j.readAll()).object();
        if(bytes.size()<16 || index.value("format").toInt()!=1 || index.value("config")!="s2twp" || index.value("byteLength").toInt()!=bytes.size()
            || qFromLittleEndian<quint32>(bytes.constData())!=0x43434748 || qFromLittleEndian<quint32>(bytes.constData()+4)!=1
            || qFromLittleEndian<quint32>(bytes.constData()+8)!=bytes.size()
            || QCryptographicHash::hash(bytes,QCryptographicHash::Sha256).toHex()!=index.value("sha256").toString().toLatin1())return false;
        if(!table(index.value("valueOffsets").toObject(),4,offsets)||!table(index.value("valueUnits").toObject(),2,units))return false;
        quint32 previous=0;
        for(quint32 i=0;i<offsets.length;++i){auto n=u32(offsets,i);if(n<previous||n>units.length)return false;previous=n;}
        for(const auto &name:QStringList{"CJK_Compatibility_Ideographs","STPhrases","STPhrases_GeneratedFromRegionalPhrases","STCharacters","TWPhrases","TWVariantsPhrases","TWVariants"}) {
            const auto d=index.value("dicts").toObject().value(name).toObject();Tree tree;
            if(!table(d.value("starts").toObject(),4,tree.starts)||!table(d.value("terminal").toObject(),4,tree.terminal)||!table(d.value("edges").toObject(),2,tree.edges)
                || tree.starts.length!=tree.terminal.length+1 || tree.edges.length!=tree.terminal.length-1)return false;
            quint32 start=0;
            for(quint32 i=0;i<tree.starts.length;++i){auto end=u32(tree.starts,i);if(end<start||end>tree.edges.length)return false;start=end;}
            for(quint32 i=0;i<tree.terminal.length;++i)if(u32(tree.terminal,i)>=offsets.length)return false;
            trees.insert(name,tree);
        }
        return true;
    }
    Match lookup(const QString &name,const QString &s,qsizetype pos) const {
        const auto t=trees.value(name);quint32 node=0;Match best;
        for(qsizetype j=pos;j<s.size();++j){int lo=int(u32(t.starts,node)),hi=int(u32(t.starts,node+1))-1,found=-1;
            while(lo<=hi){int mid=(lo+hi)/2;const auto c=u16(t.edges,mid);if(c==s[j].unicode()){found=mid;break;}if(c<s[j].unicode())lo=mid+1;else hi=mid-1;}
            if(found<0)break;node=quint32(found)+1;if(auto id=u32(t.terminal,node))best={id,j+1};
        }
        return best;
    }
    Match phrases(const QString &s,qsizetype p) const {auto a=lookup("STPhrases",s,p),b=lookup("STPhrases_GeneratedFromRegionalPhrases",s,p);return !a.id?b:!b.id||a.end>=b.end?a:b;}
    QString value(quint32 id) const {QString out;const auto end=u32(offsets,id);for(auto i=u32(offsets,id-1);i<end;++i)out+=QChar(u16(units,i));return out;}
    static qsizetype charLength(const QString &s,qsizetype i){return s[i].isHighSurrogate()&&i+1<s.size()&&s[i+1].isLowSurrogate()?2:1;}
    static qsizetype unmatched(const QString &s,qsizetype i){qsizetype p=i;int remaining=1;while(p<s.size()&&remaining){const auto n=charLength(s,p);const uint cp=n==2?QChar::surrogateToUcs4(s[p],s[p+1]):s[p].unicode();const int arity=cp==0x2ff2||cp==0x2ff3?3:(cp>=0x2ff0&&cp<=0x2ffd)||cp==0x31ef?2:cp==0x2ffe||cp==0x2fff?1:0;remaining+=arity-1;p+=n;}return remaining?charLength(s,i):p-i;}
    QString convert(const QString &s,int stage) const {QString out;for(qsizetype i=0;i<s.size();){Match m;if(stage==0)m=lookup("CJK_Compatibility_Ideographs",s,i);else if(stage==1){m=phrases(s,i);if(!m.id)m=lookup("STCharacters",s,i);}else{m=lookup("TWPhrases",s,i);if(!m.id)m=lookup("TWVariantsPhrases",s,i);if(!m.id)m=lookup("TWVariants",s,i);}if(m.id){out+=value(m.id);i=m.end;}else{auto n=unmatched(s,i);out+=s.mid(i,n);i+=n;}}return out;}
public:
    QString text(const QString &raw) {
        if(raw.isEmpty()||raw.size()>8192)return raw;
        if(auto *found=cache.object(raw))return *found;
        if(!attempted)valid=load();if(!valid)return raw;
        const auto s=convert(raw,0);QString out;qsizetype start=0;
        for(qsizetype i=0;i<s.size();){auto m=phrases(s,i);if(m.id){if(start<i)out+=convert(convert(s.mid(start,i-start),1),2);out+=convert(convert(s.mid(i,m.end-i),1),2);i=m.end;start=i;}else i+=unmatched(s,i);}
        if(start<s.size())out+=convert(convert(s.mid(start),1),2);
        cache.insert(raw,new QString(out),int((raw.size()+out.size())*2));return out;
    }
};
