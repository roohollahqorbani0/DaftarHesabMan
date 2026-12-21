package ir.daftarhesab.man

import android.app.*
import android.os.Bundle
import android.content.*
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.text.NumberFormat
import java.util.Locale

private const val GREEN = 0xFF16865B.toInt()
private const val PALE = 0xFFEAF6F0.toInt()
private const val INK = 0xFF17251F.toInt()
private const val MUTED = 0xFF68766F.toInt()

class Store(ctx: Context) : SQLiteOpenHelper(ctx, "daftar_hesab.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE people(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, phone TEXT DEFAULT '')")
        db.execSQL("CREATE TABLE tx(id INTEGER PRIMARY KEY AUTOINCREMENT, person_id INTEGER, amount INTEGER NOT NULL, kind TEXT NOT NULL, note TEXT, created TEXT DEFAULT CURRENT_TIMESTAMP)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
    fun addPerson(name:String, phone:String) { writableDatabase.execSQL("INSERT INTO people(name,phone) VALUES(?,?)", arrayOf(name,phone)) }
    fun people(): List<Triple<Long,String,String>> {
        val out= mutableListOf<Triple<Long,String,String>>()
        readableDatabase.rawQuery("SELECT id,name,phone FROM people ORDER BY name",null).use { c -> while(c.moveToNext()) out.add(Triple(c.getLong(0),c.getString(1),c.getString(2))) }
        return out
    }
    fun addTx(person:Long, amount:Long, kind:String, note:String) {
        writableDatabase.execSQL("INSERT INTO tx(person_id,amount,kind,note) VALUES(?,?,?,?)", arrayOf(person,amount,kind,note))
    }
    fun peopleCount():Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM people",null).use { it.moveToFirst(); return it.getInt(0) }
    }
    fun transactionCount():Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM tx",null).use { it.moveToFirst(); return it.getInt(0) }
    }
    fun totals(): Pair<Long,Long> {
        var debt=0L; var credit=0L
        readableDatabase.rawQuery("SELECT kind,COALESCE(SUM(amount),0) FROM tx GROUP BY kind",null).use { c ->
            while(c.moveToNext()) if(c.getString(0)=="بدهکاری") debt=c.getLong(1) else credit=c.getLong(1)
        }
        return debt to credit
    }
    fun balance(person:Long):Long {
        readableDatabase.rawQuery("SELECT COALESCE(SUM(CASE WHEN kind='بستانکاری' THEN amount ELSE -amount END),0) FROM tx WHERE person_id=?", arrayOf(person.toString())).use { c -> c.moveToFirst(); return c.getLong(0) }
    }
    fun transactions(): JSONArray {
        val arr=JSONArray()
        readableDatabase.rawQuery("SELECT person_id,amount,kind,note,created FROM tx ORDER BY id",null).use { c ->
            while(c.moveToNext()) arr.put(JSONObject().put("person_id",c.getLong(0)).put("amount",c.getLong(1)).put("kind",c.getString(2)).put("note",c.getString(3)).put("created",c.getString(4)))
        }
        return arr
    }
    data class TxRow(val id:Long, val personId:Long, val personName:String, val amount:Long, val kind:String, val note:String, val created:String)
    fun transactionRows(person:Long?=null): List<TxRow> {
        val out= mutableListOf<TxRow>()
        val sql = "SELECT tx.id,tx.person_id,people.name,tx.amount,tx.kind,COALESCE(tx.note,''),COALESCE(tx.created,'') FROM tx LEFT JOIN people ON people.id=tx.person_id " +
            (if(person==null) "" else "WHERE tx.person_id=? ") + "ORDER BY tx.id DESC"
        readableDatabase.rawQuery(sql, if(person==null) null else arrayOf(person.toString())).use { c ->
            while(c.moveToNext()) out.add(TxRow(c.getLong(0),c.getLong(1),c.getString(2) ?: "شخص حذف‌شده",c.getLong(3),c.getString(4),c.getString(5),c.getString(6)))
        }
        return out
    }
    fun updateTx(id:Long, person:Long, amount:Long, kind:String, note:String) {
        writableDatabase.execSQL("UPDATE tx SET person_id=?,amount=?,kind=?,note=? WHERE id=?", arrayOf(person,amount,kind,note,id))
    }
    fun deleteTx(id:Long) { writableDatabase.delete("tx","id=?",arrayOf(id.toString())) }

    fun exportJson():String {
        val p=JSONArray()
        people().forEach { p.put(JSONObject().put("id",it.first).put("name",it.second).put("phone",it.third)) }
        return JSONObject().put("format","daftar-hesab-man-v1")
            .put("app","دفتر حساب من").put("exported_at",System.currentTimeMillis())
            .put("people",p).put("transactions",transactions()).toString(2)
    }
    fun importJson(json:String) {
        val obj=JSONObject(json); require(obj.optString("format")=="daftar-hesab-man-v1")
        val db=writableDatabase; db.beginTransaction()
        try {
            db.delete("tx",null,null); db.delete("people",null,null)
            val ids=mutableMapOf<Long,Long>(); val p=obj.getJSONArray("people")
            for(i in 0 until p.length()) { val x=p.getJSONObject(i); db.execSQL("INSERT INTO people(name,phone) VALUES(?,?)",arrayOf(x.getString("name"),x.optString("phone"))); ids[x.getLong("id")]=db.rawQuery("SELECT last_insert_rowid()",null).use { it.moveToFirst(); it.getLong(0) } }
            val a=obj.getJSONArray("transactions")
            for(i in 0 until a.length()) { val x=a.getJSONObject(i); db.execSQL("INSERT INTO tx(person_id,amount,kind,note,created) VALUES(?,?,?,?,?)",arrayOf(ids[x.optLong("person_id")] ?: 0L,x.getLong("amount"),x.getString("kind"),x.optString("note"),x.optString("created"))) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
}

class MainActivity : Activity() {
    private lateinit var store:Store
    private lateinit var body:LinearLayout
    private val nf=NumberFormat.getNumberInstance(Locale("fa","IR"))
    private val createBackup=4101; private val openBackup=4102
    private val prefs by lazy { getSharedPreferences("security", MODE_PRIVATE) }
    private var unlocked=false
    private var pendingPdf:ByteArray?=null
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState); store=Store(this)
        val pin=prefs.getString("pin", null)
        if(pin.isNullOrBlank()) { unlocked=true; showHome() } else showLock()
    }
    private fun money(v:Long)=nf.format(v)+" تومان"
    private fun base(title:String):LinearLayout {
        val outer=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }
        val bar=TextView(this).apply { text=title; textSize=21f; typeface=Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE); setBackgroundColor(GREEN); gravity=Gravity.CENTER_VERTICAL or Gravity.RIGHT; setPadding(22,22,22,22) }
        outer.addView(bar,LinearLayout.LayoutParams(-1,-2))
        val scroll=ScrollView(this)
        body=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(18,18,18,24) }
        scroll.addView(body); outer.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        val nav=LinearLayout(this).apply { gravity=Gravity.CENTER; setPadding(4,8,4,8); setBackgroundColor(PALE) }
        listOf("خانه","اشخاص","ثبت تراکنش","پشتیبان").forEachIndexed { i,s -> val b=Button(this).apply { text=s; textSize=12f; setTextColor(GREEN); setOnClickListener { when(i){0->showHome();1->showPeople();2->showTransaction();else->showBackup()} } }; nav.addView(b,LinearLayout.LayoutParams(0,-2,1f)) }
        outer.addView(nav); return outer
    }
    private fun label(s:String,size:Float=15f):TextView=TextView(this).apply { text=s; textSize=size; setTextColor(INK); setPadding(4,10,4,10) }
    private fun btn(s:String, action:()->Unit)=Button(this).apply { text=s; setTextColor(Color.WHITE); setBackgroundColor(GREEN); setOnClickListener { action() } }
    private fun field(hint:String)=EditText(this).apply { this.hint=hint; textSize=15f; setSingleLine(true); setPadding(14,12,14,12) }
    private fun autoBackup() {
        try { openFileOutput("automatic-backup.json", MODE_PRIVATE).bufferedWriter().use { it.write(store.exportJson()) } } catch (_:Exception) {}
    }
    private fun showLock() {
        val root=base("دفتر حساب من")
        body.addView(label("برای ورود، رمز چهاررقمی را وارد کنید.",17f))
        val pin=field("رمز عبور").apply { inputType=android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD }
        body.addView(pin)
        body.addView(btn("ورود") {
            if(pin.text.toString()==prefs.getString("pin","")) { unlocked=true; showHome() } else toast("رمز واردشده صحیح نیست")
        })
        setContentView(root)
    }
    private fun showSecurity() {
        val root=base("امنیت برنامه")
        body.addView(label("برای محافظت از دفتر حساب، یک رمز چهاررقمی تعیین کنید."))
        val pin=field("رمز چهاررقمی جدید").apply { inputType=android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD }
        body.addView(pin)
        body.addView(btn("ذخیره رمز") {
            val value=pin.text.toString()
            if(!value.matches(Regex("\\d{4}"))) toast("رمز باید دقیقاً چهار رقم باشد")
            else { prefs.edit().putString("pin",value).apply(); toast("رمز ورود فعال شد"); showHome() }
        })
        body.addView(btn("غیرفعال‌کردن رمز") { prefs.edit().remove("pin").apply(); toast("قفل غیرفعال شد"); showHome() })
        setContentView(root)
    }
    private fun showHistory(person:Long?=null) {
        val root=base(if(person==null) "گردش همه حساب‌ها" else "گردش حساب شخص")
        val rows=store.transactionRows(person)
        if(rows.isEmpty()) body.addView(label("تراکنشی ثبت نشده است."))
        rows.forEach { tx ->
            val card=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(12,8,12,8); setBackgroundColor(PALE) }
            card.addView(label(tx.personName,16f))
            card.addView(label("${tx.kind} · ${money(tx.amount)}",15f))
            if(tx.note.isNotBlank()) card.addView(label(tx.note,13f))
            card.addView(label(tx.created,11f).apply { setTextColor(MUTED) })
            val actions=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL }
            val edit=Button(this).apply { text="ویرایش"; setOnClickListener { editTransaction(tx) } }
            val del=Button(this).apply { text="حذف"; setOnClickListener {
                AlertDialog.Builder(this@MainActivity).setTitle("حذف تراکنش").setMessage("این تراکنش حذف شود؟")
                    .setNegativeButton("انصراف",null).setPositiveButton("حذف") { _,_ -> store.deleteTx(tx.id); autoBackup(); showHistory(person) }.show()
            } }
            val pdf=Button(this).apply { text="رسید PDF"; setOnClickListener { createReceipt(tx) } }
            actions.addView(edit,LinearLayout.LayoutParams(0,-2,1f)); actions.addView(del,LinearLayout.LayoutParams(0,-2,1f)); actions.addView(pdf,LinearLayout.LayoutParams(0,-2,1f))
            card.addView(actions); body.addView(card); body.addView(space())
        }
        setContentView(root)
    }
    private fun editTransaction(tx:Store.TxRow) {
        val ps=store.people(); if(ps.isEmpty()) return
        val panel=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(20,8,20,0) }
        val who=Spinner(this); who.adapter=ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,ps.map{it.second})
        who.setSelection(ps.indexOfFirst{it.first==tx.personId}.coerceAtLeast(0))
        val kind=Spinner(this); kind.adapter=ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,listOf("بدهکاری","بستانکاری")); kind.setSelection(if(tx.kind=="بستانکاری") 1 else 0)
        val amount=field("مبلغ").apply { setText(tx.amount.toString()); inputType=android.text.InputType.TYPE_CLASS_NUMBER }
        val note=field("شرح").apply { setText(tx.note) }
        panel.addView(label("طرف حساب")); panel.addView(who); panel.addView(label("نوع")); panel.addView(kind); panel.addView(label("مبلغ")); panel.addView(amount); panel.addView(label("شرح")); panel.addView(note)
        AlertDialog.Builder(this).setTitle("ویرایش تراکنش").setView(panel)
            .setNegativeButton("انصراف",null).setPositiveButton("ذخیره") { _,_ ->
                val n=amount.text.toString().toLongOrNull()
                if(n==null || n<=0) toast("مبلغ معتبر وارد کنید") else { store.updateTx(tx.id,ps[who.selectedItemPosition].first,n,kind.selectedItem.toString(),note.text.toString()); autoBackup(); showHistory() }
            }.show()
    }
    private fun createReceipt(tx:Store.TxRow) {
        try {
            val doc=android.graphics.pdf.PdfDocument()
            val page=doc.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(595,842,1).create())
            val paint=android.graphics.Paint().apply { color=Color.BLACK; textSize=20f; textAlign=android.graphics.Paint.Align.RIGHT }
            val lines=listOf("رسید تراکنش - دفتر حساب من","طرف حساب: ${tx.personName}","نوع: ${tx.kind}","مبلغ: ${money(tx.amount)}","شرح: ${tx.note}","تاریخ ثبت: ${tx.created}")
            var y=100
            lines.forEach { page.canvas.drawText(it,550f,y.toFloat(),paint); y+=55 }
            doc.finishPage(page)
            val bytes=java.io.ByteArrayOutputStream()
            doc.writeTo(bytes); doc.close()
            val intent=Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf")
                .putExtra(Intent.EXTRA_TITLE,"receipt-${tx.id}.pdf")
            pendingPdf=bytes.toByteArray()
            startActivityForResult(intent, 4103)
        } catch(e:Exception) { toast("ساخت رسید ناموفق بود: ${e.message}") }
    }

    private fun showHome() {
        val root=base("دفتر حساب من"); body.addView(label("سلام! به دفتر حساب خودت خوش آمدی",19f))
        val t=store.totals()
        body.addView(label("خلاصه حساب‌ها",17f))
        body.addView(label("تعداد طرف‌حساب‌ها: ${nf.format(store.peopleCount())}"))
        body.addView(label("تعداد تراکنش‌ها: ${nf.format(store.transactionCount())}"))
        body.addView(label("مجموع بدهکاری‌ها:  ${money(t.first)}"))
        body.addView(label("مجموع بستانکاری‌ها:  ${money(t.second)}"))
        body.addView(label("مانده خالص:  ${money(t.second-t.first)}",20f))
        body.addView(label("دسترسی سریع",17f))
        body.addView(btn("＋ افزودن شخص") { showAddPerson() })
        body.addView(btn("＋ ثبت تراکنش") { showTransaction() })
        body.addView(btn("مشاهده گردش حساب‌ها") { showHistory() })
        body.addView(btn("تنظیم رمز ورود") { showSecurity() })
        body.addView(label("وضعیت ذخیره‌سازی: فعال · آفلاین",14f).apply { setTextColor(GREEN) })
        body.addView(label("اطلاعات روی همین گوشی نگهداری می‌شود. برای انتقال به گوشی دیگر، فایل پشتیبان بگیر.",13f).apply { setTextColor(MUTED) })
        setContentView(root)
    }
    private fun showPeople() {
        val root=base("اشخاص و طرف‌حساب‌ها")
        body.addView(btn("＋ افزودن شخص") { showAddPerson() })
        val ps=store.people()
        if(ps.isEmpty()) body.addView(label("هنوز شخصی ثبت نشده است."))
        ps.forEach { p ->
            val card=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(12,8,12,8); setBackgroundColor(PALE) }
            card.addView(label(p.second,17f)); if(p.third.isNotBlank()) card.addView(label(p.third,13f))
            val bal=store.balance(p.first)
            card.addView(label(if(bal>=0) "بستانکار: ${money(bal)}" else "بدهکار: ${money(-bal)}",14f))
            card.addView(btn("ثبت تراکنش برای این شخص") { showTransaction(p.first) })
            card.addView(btn("مشاهده گردش حساب") { showHistory(p.first) })
            body.addView(card); body.addView(space())
        }
        setContentView(root)
    }
    private fun space()=View(this).apply { layoutParams=LinearLayout.LayoutParams(1,12) }
    private fun showAddPerson() {
        val root=base("افزودن شخص")
        val name=field("نام و نام خانوادگی"); val phone=field("شماره تماس (اختیاری)")
        body.addView(label("نام شخص")); body.addView(name); body.addView(label("شماره تماس")); body.addView(phone)
        body.addView(btn("ذخیره شخص") { if(name.text.toString().trim().isEmpty()) toast("نام را وارد کنید") else { store.addPerson(name.text.toString().trim(),phone.text.toString()); autoBackup(); showPeople() } })
        setContentView(root)
    }
    private fun showTransaction(preselect:Long?=null) {
        val root=base("ثبت تراکنش")
        val ps=store.people()
        if(ps.isEmpty()) { body.addView(label("ابتدا یک شخص اضافه کنید.")); body.addView(btn("افزودن شخص") { showAddPerson() }); setContentView(root); return }
        val names=ps.map{it.second}; val spinner=Spinner(this)
        spinner.adapter=ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,names)
        if(preselect!=null) spinner.setSelection(ps.indexOfFirst{it.first==preselect}.coerceAtLeast(0))
        val kind=Spinner(this); kind.adapter=ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,listOf("بدهکاری","بستانکاری"))
        val amount=field("مبلغ به تومان").apply { inputType=android.text.InputType.TYPE_CLASS_NUMBER }
        val note=field("شرح تراکنش (اختیاری)")
        body.addView(label("طرف حساب")); body.addView(spinner); body.addView(label("نوع تراکنش")); body.addView(kind); body.addView(label("مبلغ")); body.addView(amount); body.addView(label("توضیحات")); body.addView(note)
        body.addView(btn("ثبت تراکنش") { val n=amount.text.toString().replace(",","").trim().toLongOrNull(); if(n==null||n<=0) toast("مبلغ معتبر وارد کنید") else { store.addTx(ps[spinner.selectedItemPosition].first,n,kind.selectedItem.toString(),note.text.toString()); autoBackup(); toast("تراکنش ثبت شد"); showHome() } })
        setContentView(root)
    }
    private fun showBackup() {
        val root=base("پشتیبان‌گیری و بازیابی")
        body.addView(label("حالت فعلی: ذخیره‌سازی محلی و مستقل از اینترنت",15f))
        body.addView(label("اطلاعات حساب‌ها در پایگاه داده داخلی گوشی ثبت می‌شوند و با بستن برنامه از بین نمی‌روند."))
        body.addView(label("برای انتقال یا نگهداری امن اطلاعات، فایل پشتیبان JSON بسازید."))
        body.addView(btn("ساخت فایل پشتیبان") { val i=Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/json").putExtra(Intent.EXTRA_TITLE,"daftar-hesab-backup.json"); startActivityForResult(i,createBackup) })
        body.addView(btn("بازیابی از فایل پشتیبان") { val i=Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/json"); startActivityForResult(i,openBackup) })
        body.addView(btn("بازیابی آخرین پشتیبان خودکار") {
            try { val json=openFileInput("automatic-backup.json").bufferedReader().use{it.readText()}; store.importJson(json); toast("پشتیبان خودکار بازیابی شد"); showHome() }
            catch(e:Exception) { toast("پشتیبان خودکاری پیدا نشد") }
        })
        body.addView(label("پس از ثبت، ویرایش یا حذف اطلاعات، نسخه پشتیبان خودکار داخل حافظه خصوصی برنامه به‌روزرسانی می‌شود.",13f).apply{setTextColor(MUTED)})
        body.addView(label("توجه: این نسخه هنوز به اینترنت یا سرور متصل نیست. برای پشتیبان‌گیری آنلاین واقعی باید بعداً سرور ایرانی و حساب کاربری راه‌اندازی شود. هیچ اطلاعاتی بدون اجازه شما ارسال نمی‌شود.",13f).apply{setTextColor(MUTED)})
        setContentView(root)
    }
    @Deprecated("Deprecated in Android but supported")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(resultCode!=RESULT_OK) return
        val uri=data?.data ?: return
        try {
            if(requestCode==createBackup) contentResolver.openOutputStream(uri)?.bufferedWriter()?.use{it.write(store.exportJson())}
            else if(requestCode==openBackup) { val json=contentResolver.openInputStream(uri)?.bufferedReader()?.use{it.readText()} ?: ""; store.importJson(json); autoBackup() }
            else if(requestCode==4103) { val bytes=pendingPdf ?: byteArrayOf(); contentResolver.openOutputStream(uri)?.use{it.write(bytes)}; pendingPdf=null; toast("رسید PDF ذخیره شد"); return }
            toast(if(requestCode==createBackup) "فایل پشتیبان ساخته شد" else "اطلاعات بازیابی شد"); showHome()
        } catch(e:Exception) { toast("خطا در انجام عملیات: ${e.message}") }
    }
    private fun toast(s:String)=Toast.makeText(this,s,Toast.LENGTH_LONG).show()
}
