package com.voltpulse.app
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class HistoryPoint(val time:Long,val level:Int,val temperatureC:Double?,val voltageMv:Int?,val status:String?,val source:String?,val chargeCounterUah:Int?,val currentMa:Double?,val screenOn:Boolean?)
data class ChargeSession(val start:Long,val end:Long?,val startLevel:Int,val endLevel:Int?,val type:String)
data class HistoryImportResult(val importedSamples:Int,val importedSessions:Int,val skippedDuplicates:Int)

class HistoryStore(context:Context):SQLiteOpenHelper(context,"voltpulse_history.db",null,3){
 override fun onCreate(db:SQLiteDatabase){
  db.execSQL("CREATE TABLE samples(id INTEGER PRIMARY KEY AUTOINCREMENT,time INTEGER NOT NULL,level INTEGER NOT NULL,temp REAL,voltage INTEGER,current REAL,status TEXT,source TEXT,charge_counter INTEGER,screen_on INTEGER)")
  db.execSQL("CREATE INDEX samples_time_idx ON samples(time)")
  db.execSQL("CREATE TABLE sessions(id INTEGER PRIMARY KEY AUTOINCREMENT,start_time INTEGER NOT NULL,end_time INTEGER,start_level INTEGER NOT NULL,end_level INTEGER,session_type TEXT NOT NULL DEFAULT 'Charging')")
 }
 override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int){
  if(oldVersion<2) db.execSQL("ALTER TABLE samples ADD COLUMN charge_counter INTEGER")
  if(oldVersion<3) {
   db.execSQL("ALTER TABLE samples ADD COLUMN screen_on INTEGER")
   db.execSQL("ALTER TABLE sessions ADD COLUMN session_type TEXT NOT NULL DEFAULT 'Charging'")
  }
 }
 @Synchronized fun addSample(s:BatterySnapshot,time:Long=System.currentTimeMillis()){
  val level=s.level?:return
  writableDatabase.execSQL("INSERT INTO samples(time,level,temp,voltage,current,status,source,charge_counter,screen_on) VALUES(?,?,?,?,?,?,?,?,?)",arrayOf(time,level,s.temperatureC,s.voltageMv,s.currentMa,s.status,s.source,s.chargeCounterUah,if(s.screenInteractive)1 else 0))
  writableDatabase.execSQL("DELETE FROM samples WHERE time < ?",arrayOf(time-30L*24*60*60*1000))
 }
 fun samples(hours:Int=24):List<HistoryPoint>{
  val out=mutableListOf<HistoryPoint>();val cutoff=System.currentTimeMillis()-hours.toLong()*3600000
  readableDatabase.rawQuery("SELECT time,level,temp,voltage,status,source,charge_counter,current,screen_on FROM samples WHERE time>=? ORDER BY time",arrayOf(cutoff.toString())).use{c->while(c.moveToNext())out+=HistoryPoint(c.getLong(0),c.getInt(1),if(c.isNull(2))null else c.getDouble(2),if(c.isNull(3))null else c.getInt(3),if(c.isNull(4))null else c.getString(4),if(c.isNull(5))null else c.getString(5),if(c.isNull(6))null else c.getInt(6),if(c.isNull(7))null else c.getDouble(7),if(c.isNull(8))null else c.getInt(8)==1)}
  return out
 }
 @Synchronized fun syncSession(time:Long,level:Int?,type:String?){
  val db=writableDatabase
  val active=db.rawQuery("SELECT id,session_type FROM sessions WHERE end_time IS NULL AND end_level IS NULL ORDER BY id DESC LIMIT 1",null).use{cur->
   if(cur.moveToFirst()) Pair(cur.getLong(0),cur.getString(1)) else null
  }
  if(active?.second==type && type!=null)return
  if(active!=null)db.execSQL("UPDATE sessions SET end_time=?,end_level=? WHERE id=?",arrayOf(time,level,active.first))
  if(type!=null && level!=null)db.execSQL("INSERT INTO sessions(start_time,start_level,session_type) VALUES(?,?,?)",arrayOf(time,level,type))
 }
 fun samplesSince(startTime:Long):List<CapacitySample>{
  val out=mutableListOf<CapacitySample>()
  readableDatabase.rawQuery("SELECT time,level,charge_counter,status,source FROM samples WHERE time>=? ORDER BY time",arrayOf(startTime.toString())).use{c->
   while(c.moveToNext())out+=CapacitySample(c.getLong(0),c.getInt(1),if(c.isNull(2))null else c.getInt(2),if(c.isNull(3))null else c.getString(3),if(c.isNull(4))null else c.getString(4))
  }
  return out
 }
 fun capacitySamplesBetween(startTime:Long,endTime:Long):List<CapacitySample>{
  val out=mutableListOf<CapacitySample>()
  readableDatabase.rawQuery("SELECT time,level,charge_counter,status,source FROM samples WHERE time>=? AND time<=? ORDER BY time",arrayOf(startTime.toString(),endTime.toString())).use{c->
   while(c.moveToNext())out+=CapacitySample(c.getLong(0),c.getInt(1),if(c.isNull(2))null else c.getInt(2),if(c.isNull(3))null else c.getString(3),if(c.isNull(4))null else c.getString(4))
  }
  return out
 }
 fun samplesBetween(startTime:Long,endTime:Long):List<HistoryPoint>{
  val out=mutableListOf<HistoryPoint>()
  readableDatabase.rawQuery("SELECT time,level,temp,voltage,status,source,charge_counter,current,screen_on FROM samples WHERE time>=? AND time<=? ORDER BY time",arrayOf(startTime.toString(),endTime.toString())).use{c->
   while(c.moveToNext())out+=HistoryPoint(c.getLong(0),c.getInt(1),if(c.isNull(2))null else c.getDouble(2),if(c.isNull(3))null else c.getInt(3),if(c.isNull(4))null else c.getString(4),if(c.isNull(5))null else c.getString(5),if(c.isNull(6))null else c.getInt(6),if(c.isNull(7))null else c.getDouble(7),if(c.isNull(8))null else c.getInt(8)==1)
  }
  return out
 }
 fun samplesForSessions(sessions:List<ChargeSession>,now:Long=System.currentTimeMillis()):List<List<HistoryPoint>>{
  if(sessions.isEmpty())return emptyList()
  val minStart=sessions.minOf{it.start}
  val maxEnd=sessions.maxOf{it.end ?: now}
  val all=samplesBetween(minStart,maxEnd)
  return sessions.map{s->val end=s.end ?: now;all.filter{it.time in s.start..end}}
 }
 fun sessions():List<ChargeSession>{
  val out=mutableListOf<ChargeSession>()
  readableDatabase.rawQuery("SELECT start_time,end_time,start_level,end_level,session_type FROM sessions ORDER BY start_time DESC LIMIT 100",null).use{c->while(c.moveToNext())out+=ChargeSession(c.getLong(0),if(c.isNull(1))null else c.getLong(1),c.getInt(2),if(c.isNull(3))null else c.getInt(3),c.getString(4))}
  return out
 }
 @Synchronized fun importCsv(csv:String):HistoryImportResult {
  // Parse and validate the complete document before opening a write transaction.
  val parsed=HistoryCsvCodec.parse(csv)
  val db=writableDatabase
  var importedSamples=0
  var importedSessions=0
  var skipped=0
  data class SampleKey(val time:Long,val level:Int,val temp:Double?,val voltage:Int?,val current:Double?,val status:String?,val source:String?,val charge:Int?,val screenOn:Boolean?)
  data class SessionKey(val start:Long,val end:Long?,val startLevel:Int,val endLevel:Int?,val type:String)
  db.beginTransaction()
  try {
   val sampleKeys=mutableSetOf<SampleKey>()
   db.rawQuery("SELECT time,level,temp,voltage,current,status,source,charge_counter,screen_on FROM samples",null).use{c->
    while(c.moveToNext()) sampleKeys+=SampleKey(c.getLong(0),c.getInt(1),if(c.isNull(2))null else c.getDouble(2),if(c.isNull(3))null else c.getInt(3),if(c.isNull(4))null else c.getDouble(4),if(c.isNull(5))null else c.getString(5),if(c.isNull(6))null else c.getString(6),if(c.isNull(7))null else c.getInt(7),if(c.isNull(8))null else c.getInt(8)==1)
   }
   val sessionKeys=mutableSetOf<SessionKey>()
   db.rawQuery("SELECT start_time,end_time,start_level,end_level,session_type FROM sessions",null).use{c->
    while(c.moveToNext()) sessionKeys+=SessionKey(c.getLong(0),if(c.isNull(1))null else c.getLong(1),c.getInt(2),if(c.isNull(3))null else c.getInt(3),c.getString(4))
   }
   parsed.samples.forEach { p ->
    val key=SampleKey(p.time,p.level,p.temperatureC,p.voltageMv,p.currentMa,p.status,p.source,p.chargeCounterUah,p.screenOn)
    if(sampleKeys.add(key)) {
     db.execSQL("INSERT INTO samples(time,level,temp,voltage,current,status,source,charge_counter,screen_on) VALUES(?,?,?,?,?,?,?,?,?)",arrayOf(p.time,p.level,p.temperatureC,p.voltageMv,p.currentMa,p.status,p.source,p.chargeCounterUah,p.screenOn?.let{if(it)1 else 0}))
     importedSamples++
    } else skipped++
   }
   parsed.sessions.forEach { s ->
    val key=SessionKey(s.start,s.end,s.startLevel,s.endLevel,s.type)
    if(sessionKeys.add(key)) {
     db.execSQL("INSERT INTO sessions(start_time,end_time,start_level,end_level,session_type) VALUES(?,?,?,?,?)",arrayOf(s.start,s.end,s.startLevel,s.endLevel,s.type))
     importedSessions++
    } else skipped++
   }
   db.setTransactionSuccessful()
  } finally { db.endTransaction() }
  return HistoryImportResult(importedSamples,importedSessions,skipped)
 }
 fun exportCsv():String{
  val b=StringBuilder("type,timestamp,start_level,end_level,temperature_c,voltage_mv,current_ma,status,power_source,charge_counter_uah,screen_on,session_type,end_timestamp\n")
  readableDatabase.rawQuery("SELECT time,level,temp,voltage,current,status,source,charge_counter,screen_on FROM samples ORDER BY time",null).use{c->
   while(c.moveToNext())b.append("sample,").append(c.getLong(0)).append(',').append(c.getInt(1)).append(",,")
    .append(if(c.isNull(2))"" else c.getDouble(2)).append(',')
    .append(if(c.isNull(3))"" else c.getInt(3)).append(',')
    .append(if(c.isNull(4))"" else c.getDouble(4)).append(',')
    .append(quote(if(c.isNull(5))null else c.getString(5))).append(',')
    .append(quote(if(c.isNull(6))null else c.getString(6))).append(',')
    .append(if(c.isNull(7))"" else c.getInt(7)).append(',')
    .append(if(c.isNull(8))"" else if(c.getInt(8)==1)"screen_on" else "screen_off").append(",,\n")
  }
  readableDatabase.rawQuery("SELECT start_time,end_time,start_level,end_level,session_type FROM sessions ORDER BY start_time",null).use{c->
   while(c.moveToNext())b.append("session,").append(c.getLong(0)).append(',').append(c.getInt(2)).append(',')
    .append(if(c.isNull(3))"" else c.getInt(3)).append(",,,,,,,,")
    .append(quote(c.getString(4))).append(',')
    .append(if(c.isNull(1))"" else c.getLong(1)).append('\n')
  }
  return b.toString()
 }
 private fun quote(s:String?):String { val q=34.toChar(); return q + (s ?: "").replace(q.toString(), "$q$q") + q }
}
