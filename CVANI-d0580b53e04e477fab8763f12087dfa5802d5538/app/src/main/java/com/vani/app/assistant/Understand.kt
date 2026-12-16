package com.vani.app.assistant

import java.text.Normalizer

/**
 * Language repair and intent inference for spoken or typed commands: English, Hindi (Devanagari or Roman), Hinglish,
 * and any mix of them, with grammar slips, spelling slips and word-order differences.
 *
 * Pure Kotlin (no Android classes), so it is unit-tested on a JVM.
 *
 * It is a FALLBACK. [IntentMatcher.match] runs its normal matching first; only when that finds nothing is the sentence
 * given to [rewrite]. The answer is a plain English command in a form the existing matchers already understand
 * ("kholo whatsapp" -> "open whatsapp", "awaaz thodi kam kar do" -> "decrease volume"), so everything downstream
 * (fast paths, early firing, risk checks, "ask before sending") is unchanged. A command that worked before keeps working
 * exactly as before.
 *
 * Safety rules built in:
 *  - Only reversible phone controls are ever INFERRED from a vague sentence ("too dark", "can't hear"). Calling, sending
 *    and anything risky only come from an explicit request.
 *  - A negation ("mat", "nahi", "don't") or two intents joined by "and / aur / phir" returns null: the AI brain decides.
 *  - Free text (message bodies, search queries) is copied through exactly as typed.
 *  - Every rule needs ALL the words of the sentence to be understood; one unknown word and the rule does not fire.
 */
object Understand {

    // =====================================================================================================
    // 1. Devanagari -> Roman letters
    // =====================================================================================================
    fun hasDevanagari(s: String): Boolean = s.any { it in 'ऀ'..'ॿ' }

    private fun nfc(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFC)

    private val DEVA_WORDS: Map<String, String> = run {
        val m = HashMap<String, String>()
        fun a(roman: String, vararg deva: String) { deva.forEach { m[nfc(it)] = roman } }
        a("kholo", "खोलो", "खोलिए", "खोलिये", "खोलें", "खोलना", "खोलिएगा")
        a("khol", "खोल")
        a("band", "बंद", "बन्द", "बंध")
        a("karo", "करो", "करें", "करना", "कीजिए", "कीजिये", "करिए", "करिये", "कीजिएगा")
        a("kar", "कर")
        a("kardo", "करदो")
        a("do", "दो", "दे", "दीजिए", "दीजिये", "देना")
        a("chalu", "चालू", "चालु", "चालू")
        a("chalao", "चलाओ", "चलाना", "चलाइए")
        a("chalo", "चलो")
        a("shuru", "शुरू", "शुरु")
        a("badhao", "बढ़ाओ", "बढाओ", "बढ़ा", "बढ़ाना", "बढ़ाइए")
        a("ghatao", "घटाओ", "घटा", "घटाना")
        a("kam", "कम")
        a("zyada", "ज्यादा", "ज़्यादा", "अधिक")
        a("tez", "तेज़", "तेज")
        a("dheema", "धीमा", "धीमी")
        a("halka", "हल्का", "हल्की")
        a("awaaz", "आवाज़", "आवाज", "आवाज़ें")
        a("volume", "वॉल्यूम", "वोल्यूम", "वॉल्युम", "वाल्यूम")
        a("sound", "साउंड")
        a("brightness", "ब्राइटनेस", "ब्राइटनैस")
        a("roshni", "रोशनी")
        a("wifi", "वाईफाई", "वाई-फाई", "वाईफ़ाई", "वायफाय", "वाइफाई", "वायफाई", "वाई फाई")
        a("bluetooth", "ब्लूटूथ", "ब्लूटुथ")
        a("torch", "टॉर्च", "टार्च", "टोर्च")
        a("flashlight", "फ्लैशलाइट", "फ़्लैशलाइट", "फ्लैश")
        a("hotspot", "हॉटस्पॉट", "हॉट स्पॉट")
        a("airplane", "एयरप्लेन", "एरोप्लेन")
        a("location", "लोकेशन")
        a("gps", "जीपीएस")
        a("battery", "बैटरी")
        a("time", "टाइम")
        a("samay", "समय")
        a("baje", "बजे", "बजा")
        a("kitne", "कितने")
        a("kitna", "कितना")
        a("kitni", "कितनी")
        a("kya", "क्या")
        a("hai", "है", "हैं", "हो", "था", "थी")
        a("mujhe", "मुझे", "मुझको", "मेरे को")
        a("mera", "मेरा", "मेरी", "मेरे")
        a("ko", "को")
        a("se", "से")
        a("par", "पर")
        a("pe", "पे")
        a("mein", "में", "मैं")
        a("ka", "का")
        a("ki", "की")
        a("ke", "के")
        a("aur", "और")
        a("phir", "फिर", "फ़िर")
        a("bhi", "भी")
        a("to", "तो")
        a("na", "ना", "न")
        a("bhai", "भाई", "भैया")
        a("yaar", "यार")
        a("zara", "ज़रा", "जरा")
        a("thoda", "थोड़ा", "थोड़ी", "थोडा", "थोडी")
        a("please", "प्लीज़", "प्लीज", "कृपया")
        a("bhejo", "भेजो", "भेजें", "भेजना", "भेज")
        a("likho", "लिखो", "लिखना")
        a("bolo", "बोलो", "बोल", "कहो", "कह")
        a("batao", "बताओ", "बता", "बताइए", "बताना")
        a("dikhao", "दिखाओ", "दिखा", "दिखाइए", "दिखाना", "दिखाएं")
        a("sunao", "सुनाओ", "सुना", "सुनाना")
        a("padho", "पढ़ो", "पढ़ें", "पढ़ना", "पढो", "पढ़")
        a("screenshot", "स्क्रीनशॉट", "स्क्रीनशॉट")
        a("screen", "स्क्रीन")
        a("photo", "फोटो", "फ़ोटो", "तस्वीर")
        a("selfie", "सेल्फी")
        a("video", "वीडियो")
        a("camera", "कैमरा", "कैमेरा")
        a("gana", "गाना", "गाने", "गीत", "गाना")
        a("music", "म्यूज़िक", "म्यूजिक")
        a("song", "सॉन्ग", "सोंग")
        a("agla", "अगला", "अगली", "अगले")
        a("pichla", "पिछला", "पिछली", "पिछले")
        a("wapas", "वापस")
        a("peeche", "पीछे")
        a("upar", "ऊपर")
        a("neeche", "नीचे")
        a("daayen", "दाएं", "दायें", "दाएँ")
        a("baayen", "बाएं", "बायें", "बाएँ")
        a("lock", "लॉक", "लाॅक")
        a("scroll", "स्क्रोल")
        a("swipe", "स्वाइप")
        a("tap", "टैप")
        a("click", "क्लिक")
        a("dabao", "दबाओ", "दबाना")
        a("notification", "नोटिफिकेशन", "नोटिफ़िकेशन")
        a("notifications", "नोटिफिकेशंस", "नोटिफ़िकेशंस")
        a("call", "कॉल", "काल")
        a("phone", "फोन", "फ़ोन", "मोबाइल")
        a("message", "मैसेज", "मेसेज", "मैसेजेस", "संदेश")
        a("sms", "एसएमएस")
        a("text", "टेक्स्ट")
        a("alarm", "अलार्म", "अलार्म")
        a("timer", "टाइमर")
        a("stopwatch", "स्टॉपवॉच", "स्टॉप वॉच")
        a("minute", "मिनट", "मिनिट")
        a("ghanta", "घंटा", "घंटे", "घण्टा", "घण्टे")
        a("second", "सेकंड", "सेकेंड")
        a("subah", "सुबह")
        a("shaam", "शाम")
        a("raat", "रात")
        a("dopahar", "दोपहर")
        a("aaj", "आज")
        a("kal", "कल")
        a("parso", "परसों")
        a("tareekh", "तारीख", "तारीख़")
        a("din", "दिन")
        a("lagao", "लगाओ", "लगा", "लगाना")
        a("dhundo", "ढूंढो", "ढूँढो", "ढूंढ", "ढूंढना")
        a("khojo", "खोजो", "खोज")
        a("search", "सर्च")
        a("uthao", "उठाओ", "उठाना", "उठाइए")
        a("kaato", "काटो", "काट")
        a("mode", "मोड")
        a("on", "ऑन", "ओन")
        a("off", "ऑफ", "ऑफ़")
        a("whatsapp", "व्हाट्सएप", "व्हाट्सऐप", "वॉट्सऐप", "वाट्सएप", "वॉट्सएप", "व्हाट्सअप", "वाट्सऐप")
        a("youtube", "यूट्यूब", "यूटयूब", "यू ट्यूब")
        a("google", "गूगल", "गुगल")
        a("chrome", "क्रोम")
        a("gmail", "जीमेल", "जी मेल")
        a("instagram", "इंस्टाग्राम", "इंस्टा")
        a("facebook", "फेसबुक", "फ़ेसबुक")
        a("telegram", "टेलीग्राम")
        a("snapchat", "स्नैपचैट")
        a("netflix", "नेटफ्लिक्स")
        a("amazon", "अमेज़न", "अमेज़ॉन", "अमेजन")
        a("flipkart", "फ्लिपकार्ट")
        a("spotify", "स्पॉटिफाई")
        a("maps", "मैप्स", "मैप", "मैप")
        a("gallery", "गैलरी")
        a("settings", "सेटिंग", "सेटिंग्स", "सेटिंग्ज")
        a("calculator", "कैलकुलेटर", "कैल्कुलेटर")
        a("clock", "घड़ी", "क्लॉक")
        a("ek", "एक")
        a("teen", "तीन")
        a("char", "चार")
        a("paanch", "पाँच", "पांच")
        a("chhe", "छह", "छः", "छे")
        a("saat", "सात")
        a("aath", "आठ")
        a("nau", "नौ")
        a("das", "दस")
        a("gyarah", "ग्यारह")
        a("barah", "बारह")
        a("terah", "तेरह")
        a("chaudah", "चौदह")
        a("pandrah", "पंद्रह", "पन्द्रह")
        a("solah", "सोलह")
        a("satrah", "सत्रह")
        a("atharah", "अठारह")
        a("unnis", "उन्नीस")
        a("bees", "बीस")
        a("tees", "तीस")
        a("chalis", "चालीस")
        a("pachas", "पचास")
        a("sau", "सौ")
        a("hoon", "हूँ", "हूं")
        a("chahiye", "चाहिए")
        a("main", "मैं")
        a("jao", "जाओ", "जाइए")
        a("home", "होम")
        a("ghar", "घर")
        a("saaf", "साफ़", "साफ")
        a("hatao", "हटाओ", "हटा")
        a("band", "बंद")
        m
    }

    private val CONS = mapOf(
        'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'ङ' to "n", 'च' to "ch", 'छ' to "chh", 'ज' to "j", 'झ' to "jh", 'ञ' to "n",
        'ट' to "t", 'ठ' to "th", 'ड' to "d", 'ढ' to "dh", 'ण' to "n", 'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n",
        'प' to "p", 'फ' to "ph", 'ब' to "b", 'भ' to "bh", 'म' to "m", 'य' to "y", 'र' to "r", 'ल' to "l", 'व' to "v", 'श' to "sh",
        'ष' to "sh", 'स' to "s", 'ह' to "h", 'ळ' to "l",
    )
    private val NUKTA = mapOf('क' to "q", 'ख' to "kh", 'ग' to "g", 'ज' to "z", 'ड' to "r", 'ढ' to "rh", 'फ' to "f")
    private val VOWELS = mapOf(
        'अ' to "a", 'आ' to "aa", 'इ' to "i", 'ई' to "ee", 'उ' to "u", 'ऊ' to "oo", 'ऋ' to "ri", 'ए' to "e", 'ऐ' to "ai",
        'ओ' to "o", 'औ' to "au", 'ऑ' to "o",
    )
    private val MATRAS = mapOf(
        'ा' to "aa", 'ि' to "i", 'ी' to "ee", 'ु' to "u", 'ू' to "oo", 'ृ' to "ri", 'े' to "e", 'ै' to "ai", 'ो' to "o",
        'ौ' to "au", 'ॉ' to "o", 'ॅ' to "e",
    )

    /** Letter-by-letter Roman spelling of one Devanagari word. Hindi drops the last inherent "a" (कर = kar). */
    private fun translit(w: String): String {
        val sb = StringBuilder()
        var pendingA = false
        var i = 0
        while (i < w.length) {
            val ch = w[i]
            if (ch in CONS) {
                if (pendingA) sb.append('a')
                val nukta = i + 1 < w.length && w[i + 1] == '़'
                sb.append(if (nukta) (NUKTA[ch] ?: CONS.getValue(ch)) else CONS.getValue(ch))
                if (nukta) i++
                pendingA = true
            } else if (ch in MATRAS) {
                pendingA = false
                sb.append(MATRAS.getValue(ch))
            } else if (ch == '्') {
                pendingA = false
            } else if (ch == 'ं' || ch == 'ँ') {
                if (pendingA) sb.append('a')
                pendingA = false
                sb.append('n')
            } else if (ch == 'ः') {
                if (pendingA) sb.append('a')
                pendingA = false
                sb.append('h')
            } else if (ch in VOWELS) {
                if (pendingA) sb.append('a')
                pendingA = false
                sb.append(VOWELS.getValue(ch))
            } else if (ch in '०'..'९') {
                if (pendingA) sb.append('a')
                pendingA = false
                sb.append(ch - '०')
            } else if (ch == '़') {
                // stray nukta: nothing to add
            } else if (ch == '।' || ch == '॥') {
                pendingA = false
                sb.append(' ')
            } else {
                if (pendingA) sb.append('a')
                pendingA = false
                sb.append(ch)
            }
            i++
        }
        return sb.toString()
    }

    /** Devanagari words become Roman letters (dictionary first, then letter by letter); everything else is left alone. */
    fun toRoman(s: String): String {
        if (!hasDevanagari(s)) return s
        return nfc(s).split(Regex("\\s+")).joinToString(" ") { w ->
            if (!hasDevanagari(w)) w else {
                val bare = w.trim('.', ',', '?', '!', ';', ':', '।', '"', '\'')
                DEVA_WORDS[bare] ?: translit(w)
            }
        }
    }

    // =====================================================================================================
    // 2. Vocabulary: every spelling people use -> one canonical word
    // =====================================================================================================
    /** Surface spellings that were given two different meanings (a bug in this file; checked by the unit tests). */
    internal val lexConflicts = ArrayList<String>()

    private val LEX: Map<String, String> = run {
        val m = HashMap<String, String>()
        fun a(canon: String, vararg v: String) {
            m.putIfAbsent(canon, canon)
            v.forEach { w ->
                val old = m.put(w, canon)
                if (old != null && old != canon) lexConflicts += "$w: $old / $canon"
            }
        }
        // ---- actions and states
        a("open", "opan", "opn", "opun", "oopen", "oapen", "ope", "openn", "opon", "opening", "opened", "opens", "launch", "lanch", "lonch", "launching",
            "kholo", "khol", "kholna", "kholiye", "kholiyega", "kholein", "khole", "khola", "kholdo", "kholdijiye", "khulo", "khulwao", "khulao", "kholde")
        a("run", "chalao", "chalo", "chalu", "chaalu", "chalaao", "chalaye", "chalana", "chala", "chalado", "chaladena", "start", "starting", "started", "shuru", "sharu", "begin", "run")
        a("on", "onn", "enable", "enabled", "activate", "jalao", "jala", "jalana", "jalado", "jalaao")
        a("off", "of", "ofe", "oof", "ooff", "offf", "disable", "disabled", "deactivate", "band", "bandh", "bund", "bnd", "bujhao", "bujha", "bujhado", "bujhana", "bujhaao")
        a("stop", "stoping", "stopped", "roko", "rok", "ruko", "ruk", "rukna", "stap", "stob")
        a("close", "closing", "closed")
        a("clear", "cleared", "saaf", "saf", "hatao", "hata", "hatado", "hatana", "delete", "remove", "dismiss")
        a("up", "upar", "uper", "ooper", "high", "higher", "more", "increase", "increased", "increasing", "increse", "inkrease", "incress", "raise", "raised", "rise",
            "badhao", "badha", "badhana", "badhado", "bdhao", "barhao", "barha", "bada", "tez", "tej", "tezz", "zyada", "jyada", "jyaada", "ziada", "zyaada", "zada",
            "loud", "louder", "brighter", "bright", "ooncha", "uncha", "unchi", "badao", "bhadao", "badhaao")
        a("down", "neeche", "niche", "nicche", "nichey", "low", "lower", "less", "decrease", "decreased", "decreasing", "decrese", "dicrease", "dekrease", "decress",
            "reduce", "reduced", "reduse", "kam", "kum", "kamm", "kamao", "ghatao", "ghata", "ghatana", "ghatado", "dheema", "dheemi", "dhima", "dhimi", "halka", "halki",
            "quiet", "quieter", "softer", "soft", "dim", "dimmer", "chhota", "chota")
        a("max", "maximum", "full", "poora", "pura", "puri", "poori", "maxm", "mx")
        a("min", "minimum", "lowest")
        a("left", "baayen", "bayen", "baaye", "baye")
        a("right", "daayen", "dayen", "daaye", "daye")
        a("top")
        a("bottom")
        // ---- phone parts
        a("volume", "volyum", "volum", "wolume", "bolume", "volyume", "volumn", "vol", "sound", "sounds", "awaaz", "awaz", "aawaz", "avaz", "aavaz", "awaj", "avaj", "aavaj",
            "aawaj", "awaaj", "aawaaz", "aavaaz", "audio", "volyoom")
        a("brightness", "brightnes", "britness", "brightnass", "braitness", "brightnis", "roshni", "roshani", "roshnee", "roshanee", "ujala", "chamak")
        a("wifi", "wify", "wifai", "waifai", "vaifai", "vifi", "wifay", "waifi")
        a("bluetooth", "blutooth", "bluetoot", "blootooth", "blututh", "bluetuth", "bt")
        a("flashlight", "flaslight", "flashlite", "torch", "torchh", "tourch", "tochi", "torchlight", "flash", "batti", "bati")
        a("hotspot", "hotspott", "tethering")
        a("airplane", "aeroplane", "eroplane", "airplain", "airplen")
        a("location", "lokesan", "gps", "locations")
        a("dnd")
        a("darkmode")
        a("batterysaver")
        a("rotation", "rotate", "autorotate")
        a("nfc")
        a("ring", "ringtone", "ringer", "ringtones")
        a("notification", "notifications", "notificasion", "notifikation", "notificashun", "suchna", "notifs", "notif")
        a("time", "taim", "tym", "samay", "waqt", "vakt", "wakt")
        a("date", "tareekh", "tarikh", "taarikh", "tareek")
        a("battery", "bettery", "batery", "baatery", "battry")
        a("charging", "charge")
        a("storage", "storege", "space", "jagah", "memory")
        a("timeq"); a("dateq"); a("dayq"); a("batteryq"); a("whocalled"); a("missed")
        a("am"); a("pm")
        a("alarm", "alaram", "alarum", "elarm", "jagao", "jagana", "jaga", "jagado", "alarams", "alarms")
        a("wake", "uthana", "uthaana", "uthado", "uthaiye")
        a("pick", "uthao", "uthaao", "pickup", "receive", "recieve", "accept")
        a("timer", "taimer", "tymer", "timar", "countdown")
        a("stopwatch")
        a("screenshot", "skreenshot", "scrineshot", "scrinshot", "screenshoot", "screenshout", "skrinshot", "iskreenshot")
        a("photo", "foto", "fotu", "pic", "pics", "picture", "pictures", "photos", "image", "images", "tasveer", "tasvir")
        a("selfie", "selfi", "selfies")
        a("video", "vidio", "vedio", "videos")
        a("camera", "kemera", "camra", "kaimra", "kamera")
        a("gana", "gaana", "gane", "gaane", "gaanaa", "song", "songs", "music", "mujik", "musik", "geet", "sangeet", "mujic", "myuzik")
        a("screen", "display", "skrin")
        a("phone", "fone", "fon", "mobile", "mobail", "handset", "mob")
        a("settings", "setting", "setings", "settinks", "settngs")
        a("app", "apps", "application", "applications", "aplikation")
        a("language", "bhasha", "bhasa", "languages")
        a("internet", "net", "network", "intarnet", "nettwork")
        a("security", "suraksha")
        a("vpn")
        a("accessibility")
        a("developer")
        a("about")
        a("schedule", "calendar", "agenda", "meetings", "events", "kalendar")
        a("history", "itihas")
        a("log")
        a("recents")
        a("splitscreen")
        a("speaker", "speakerphone", "loudspeaker")
        a("silent", "sailent", "silant", "sailant", "chup")
        a("vibrate", "vibration", "vaibrate", "vibret", "vybrate", "kampan")
        a("normal", "general", "sadharan")
        a("meeting", "class", "lecture", "exam", "movie", "cinema", "theatre", "theater", "library", "classroom")
        a("dark", "andhera", "andhra", "andheri")
        a("see", "dikh", "dikhai", "dikhta", "dikhayi", "dikhe")
        a("hear", "sunai", "sunayi", "sunaai", "sunaayi")
        a("eyes", "aankh", "aankhen", "aankhon", "aankhein", "eye", "ankhen", "ankhon")
        a("ears", "kaan", "kaano", "ear", "kano")
        a("hurt", "hurts", "hurting", "chubh", "chubhna", "chubhti", "dard", "dukh", "jalan", "burning", "strain")
        a("drain", "drains", "draining", "jaldi", "finish", "finishes", "khatam", "dying")
        a("work", "chal", "chalta", "chalti", "working", "kaam")
        a("remain", "bacha", "bachi", "bache", "bachta", "remaining")
        a("come", "aa", "aana", "aati", "aata", "aaye")
        // ---- doing words
        a("call", "calls", "calling", "called", "caal", "dial", "dialing", "dialling")
        a("message", "messages", "msg", "msgs", "mesage", "mesege", "massage", "messeg", "mesaj", "mssg", "messej", "mesej", "sandesh")
        a("sms")
        a("text", "texts", "texting")
        a("send", "sending", "sent", "bhejo", "bhej", "bhejna", "bhejdo", "bhejiye", "bheje", "likho", "likh")
        a("search", "serch", "sarch", "surch", "sirch", "searching", "google", "dhundo", "dhoondo", "dhundh", "dhundna", "khojo", "khoj", "khojna", "find", "lookup")
        a("tell", "batao", "bata", "bataiye", "batana", "btao", "btana", "bolo", "bol", "bataye", "kaho", "keh", "bataen", "bataiyega")
        a("show", "dikhao", "dikha", "dikhana", "dikhado", "dikhaiye", "dekho", "dekhna", "dikhaye")
        a("read", "padho", "padh", "padhna", "sunao", "suna", "sunana", "padhiye")
        a("take", "lo", "le", "lena", "lijiye", "kheencho", "khincho", "kheench", "khinch", "khichho", "capture", "lelo")
        a("record", "shoot", "banao", "bana", "banana", "recording")
        a("play", "pley", "playing", "bajao", "baja", "bajana")
        a("pause", "pouse")
        a("next", "agla", "agli", "agle", "skip", "badlo", "badal", "badlna", "nxt")
        a("previous", "previus", "privious", "pichla", "pichli", "pichle", "prev")
        a("go", "jao", "jaao", "ja", "jana", "jaiye", "jaye", "chalte")
        a("back", "wapas", "vapas", "vapis", "wapis", "peeche", "piche", "pichhe", "pichey")
        a("home", "ghar")
        a("lock", "laak", "locked")
        a("scroll", "scrol", "skroll", "scrolling", "swipe", "swaip")
        a("tap", "dabao", "daba", "dabana", "dabado", "touch")
        a("click", "clik")
        a("cancel", "cancle", "radd")
        a("again", "dobara", "dubara", "repeat", "punah")
        a("undo", "revert", "ulta", "reverse")
        a("put", "lagao", "laga", "lagana", "lagado", "lagaiye", "lagadiya", "set", "make", "turn", "switch")
        a("talk", "baat", "baatein", "baatcheet", "baatchit")
        a("remind", "yaad", "reminder", "reminders")
        a("navigate", "navigation", "directions", "direction", "rasta", "route", "raasta")
        a("copy")
        a("paste")
        a("refresh", "reload")
        a("select", "chuno")
        a("it", "this", "that", "isko", "usko", "ise", "use", "isse", "usse", "ye", "yeh", "wo", "woh")
        a("tomorrow", "kal")
        a("today", "aaj")
        a("dayafter", "parso")
        a("morning", "subah", "subha", "savere")
        a("afternoon", "dopahar", "dophar")
        a("evening", "shaam", "sham")
        a("night", "raat", "rat", "ratri")
        a("half", "aadha", "adha", "saade", "sade")
        a("quarter", "sava")
        a("threeq", "paune", "pauna")
        a("dedh")
        a("dhai")
        a("second", "seconds", "sec", "secs", "sekand")
        a("minute", "minutes", "mins", "minat", "mint", "minit")
        a("hour", "hours", "hr", "hrs", "ghanta", "ghante")
        a("percent", "percentage", "pratishat")
        // ---- query / grammar words (underscore = carries no command meaning of its own)
        a("kya", "kyaa", "kyu")
        a("kitna", "kitne", "kitni")
        a("what", "whats", "which", "how", "kaun", "kaunsa", "konsa")
        a("not", "nahi", "nahin", "nhi", "nai", "mat", "dont", "no", "never", "without", "bina", "cant", "cannot", "wont", "doesnt", "isnt")
        a("conj", "and", "aur", "then", "phir", "fir", "also", "plus", "tatha", "baad")
        a("_do", "karo", "kar", "kro", "kr", "krdo", "kardo", "kijiye", "kijiy", "kariye", "karna", "karne", "karen", "karein", "kare", "karde", "kardiye",
            "dena", "dijiye", "de", "diya", "do", "dedo", "karao", "karwao", "karaiye", "karwa")
        a("_be", "hai", "hain", "ho", "hota", "hoga", "hu", "hun", "hoon", "tha", "thi", "raha", "rahi", "rahe", "gaya", "gayi", "gaye", "hua", "hui", "hue",
            "chahiye", "chahta", "chahti", "chahte", "is", "are", "be", "been", "was", "were", "lag", "lagta", "lagti")
        a("_very", "bahut", "bohot", "bohut", "kaafi", "kafi", "too", "very", "itna", "itni", "ekdum", "ati", "bhot", "bhut", "really", "quite", "so")
        a("_m", "ko", "se", "pe", "par", "per", "pr", "mein", "me", "mai", "ka", "ki", "ke", "liye", "tak", "wala", "wali", "wale", "ne", "at", "in", "into", "from")
        a("_s", "the", "a", "an", "please", "plz", "pls", "plzz", "plss", "kindly", "can", "could", "would", "will", "shall", "you", "u", "ur", "your", "yours",
            "i", "im", "ive", "my", "mine", "myself", "we", "us", "want", "wanna", "wants", "need", "needs", "like", "to", "for", "with", "just", "now",
            "hey", "ok", "okay", "vani", "mujhe", "mujhko", "mereko", "mera", "meri", "mere", "hamara", "hamare", "aap", "aapko", "aapka", "tum", "tumhe", "tu",
            "tera", "apna", "apni", "apne", "bhai", "bhaiya", "yaar", "yar", "dost", "bro", "sir", "madam", "ji", "jee", "na", "toh", "tho", "bhi", "bas", "ab", "abhi",
            "zara", "jara", "zaraa", "thoda", "thodi", "thora", "sa", "si", "main", "mood", "mode", "little", "bit", "kuch", "sab", "saare", "sare", "yahan", "yaha",
            "baje", "bje", "bajey", "o", "hello", "baar", "bar", "kiya", "kiye", "karke", "jaisa", "waisa", "aise", "waise", "us", "uss", "all", "sath", "saath")
        // ---- numbers (Hindi); English number words are handled by LocalControls.digitize
        val nums = listOf(
            "3" to listOf("teen"), "4" to listOf("char", "chaar"), "5" to listOf("paanch", "panch", "paach", "panch"),
            "6" to listOf("chhe", "chah", "cheh", "chhah"), "7" to listOf("saat"), "8" to listOf("aath"), "9" to listOf("nau"), "10" to listOf("das"),
            "11" to listOf("gyarah", "gyaarah", "igyarah"), "12" to listOf("barah", "baarah"), "13" to listOf("terah", "tehrah"), "14" to listOf("chaudah", "chaudaha"),
            "15" to listOf("pandrah", "pandra", "pandrha"), "16" to listOf("solah", "sola"), "17" to listOf("satrah", "satra"), "18" to listOf("atharah", "athaarah", "atharaha"),
            "19" to listOf("unnis", "unees", "unnees"), "20" to listOf("bees", "bis"), "21" to listOf("ikkis"), "22" to listOf("baais", "bais"), "23" to listOf("teis", "tais"),
            "24" to listOf("chaubis", "chaubees"), "25" to listOf("pachchis", "pachis", "pachees", "pacchis"), "26" to listOf("chhabbis", "chhabis"), "27" to listOf("sattais", "sattaees"),
            "28" to listOf("atthais", "athais"), "29" to listOf("untis", "unatis"), "30" to listOf("tees", "tis", "tiis"), "31" to listOf("ikatis"), "32" to listOf("battis", "batees"),
            "33" to listOf("tentis"), "34" to listOf("chauntis"), "35" to listOf("paintis", "paitis"), "36" to listOf("chhattis", "chhatis"), "37" to listOf("saintis"),
            "38" to listOf("adtis", "adatis"), "39" to listOf("untalis"), "40" to listOf("chalis", "chaalis"), "41" to listOf("iktalis"), "42" to listOf("bayalis", "byalis"),
            "43" to listOf("taitalis", "tetalis"), "44" to listOf("chauvalis", "chowalis"), "45" to listOf("paintalis", "paitalis"), "46" to listOf("chhiyalis"), "47" to listOf("saintalis"),
            "48" to listOf("adtalis", "adatalis"), "49" to listOf("unchas", "unchaas"), "50" to listOf("pachas", "pachaas", "pachaasa"), "51" to listOf("ikyavan"), "52" to listOf("bavan", "baavan"),
            "53" to listOf("tirpan", "trepan"), "54" to listOf("chauvan", "chauwan"), "55" to listOf("pachpan"), "56" to listOf("chhappan", "chappan"), "57" to listOf("sattavan"),
            "58" to listOf("atthavan", "athavan"), "59" to listOf("unsath"), "60" to listOf("sadth"), "61" to listOf("iksath"), "62" to listOf("baasath", "basath"),
            "63" to listOf("tirsath"), "64" to listOf("chausath"), "65" to listOf("painsath"), "66" to listOf("chhiyasath"), "67" to listOf("sadsath"), "68" to listOf("adsath"),
            "69" to listOf("unhattar"), "70" to listOf("sattar"), "71" to listOf("ikhattar"), "72" to listOf("bahattar"), "73" to listOf("tihattar"), "74" to listOf("chauhattar"),
            "75" to listOf("pachhattar", "pachattar"), "76" to listOf("chhihattar"), "77" to listOf("satattar"), "78" to listOf("athattar"), "79" to listOf("unnasi"), "80" to listOf("assi"),
            "81" to listOf("ikyasi"), "82" to listOf("bayasi"), "83" to listOf("tirasi"), "84" to listOf("chaurasi"), "85" to listOf("pachasi"), "86" to listOf("chhiyasi"),
            "87" to listOf("sattasi"), "88" to listOf("atthasi"), "89" to listOf("nawasi", "navasi"), "90" to listOf("nabbe", "nabbay"), "91" to listOf("ikyanve"), "92" to listOf("baanve", "banve"),
            "93" to listOf("tiranve"), "94" to listOf("chauranve"), "95" to listOf("pachanve"), "96" to listOf("chhiyanve"), "97" to listOf("sattanve"), "98" to listOf("atthanve"),
            "99" to listOf("ninyanve", "ninanve"), "100" to listOf("sau"),
        )
        for ((d, words) in nums) for (w in words) {
            val old = m.put(w, d)
            if (old != null && old != d) lexConflicts += "$w: $old / $d"
        }
        m["ek"] = "1"   // "ek" is "one"; the filler "ek baar" is removed by a phrase rule first
        m
    }

    // ---- fuzzy lookup for misspellings and mis-hearings: compare by sound-fold, allow one slip (two for long words)
    private fun fold(s: String): String {
        var t = s.lowercase()
        t = t.replace("chh", "#").replace("ch", "#").replace('c', 'k').replace('q', 'k')
        t = t.replace("ph", "f").replace("kh", "k").replace("gh", "g").replace("bh", "b").replace("dh", "d").replace("th", "t").replace("jh", "j").replace("sh", "s")
        t = t.replace('w', 'v').replace('z', 'j').replace('y', 'i')
        t = t.replace("ai", "e").replace("au", "o").replace("ee", "i").replace("oo", "u").replace("aa", "a").replace("ii", "i").replace("uu", "u")
        val sb = StringBuilder()
        for (ch in t) if (sb.isEmpty() || sb.last() != ch) sb.append(ch)
        return sb.toString()
    }

    private fun lev(a: String, b: String): Int {
        if (a == b) return 0
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1); cur[0] = i
            for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[b.length]
    }

    private val SHAPED: List<Pair<String, String>> by lazy {
        val byFold = HashMap<String, MutableSet<String>>()
        for ((k, v) in LEX) {
            if (k.length < 4 || v.startsWith("_") || v.all { it.isDigit() } || v in NO_FUZZY) continue
            val f = fold(k)
            if (f.length < 4) continue
            byFold.getOrPut(f) { HashSet() }.add(v)
        }
        byFold.filter { it.value.size == 1 }.map { it.key to it.value.first() }
    }
    private val NO_FUZZY = setOf("up", "down", "not", "conj", "min", "max", "on", "off", "stop", "dnd", "nfc", "vpn", "log", "top", "copy", "paste", "text", "call", "calls")
    private val fuzzyCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The canonical word for [w] when it is a slightly misspelled or mis-heard vocabulary word; otherwise [w] itself. */
    private fun canonOf(w: String): String {
        LEX[w]?.let { return it }
        if (w.all { it.isDigit() } || w.length < 4) return w
        fuzzyCache[w]?.let { return it }
        val f = fold(w)
        var best: String? = null
        var bestD = 99
        var tie = false
        val limit = if (f.length >= 8) 2 else 1
        if (f.length >= 4) for ((k, v) in SHAPED) {
            if (k[0] != f[0] || kotlin.math.abs(k.length - f.length) > limit) continue
            val d = lev(k, f)
            if (d > limit) continue
            if (d < bestD) { bestD = d; best = v; tie = false } else if (d == bestD && v != best) tie = true
        }
        val r = if (best != null && !tie) best else w
        if (fuzzyCache.size < 2000) fuzzyCache[w] = r
        return r
    }

    /** True for a Hindi number word ("pachas"), so a half-spoken "volume pachas" is waited for a moment (see LocalControls.earlyDelayMs). */
    fun isNumberWord(w: String): Boolean = LEX[w.lowercase()]?.all { it.isDigit() } == true

    /** True when the sentence stops on a joining word ("... ko", "... aur") that always has more after it. */
    fun needsMore(spoken: String): Boolean {
        val last = spoken.lowercase().replace(NONWORD, " ").trim().split(' ').lastOrNull().orEmpty()
        return last in CONTINUES
    }
    private val CONTINUES = setOf("ko", "se", "pe", "par", "per", "mein", "me", "ka", "ki", "ke", "aur", "mat", "nahi", "na", "bahut", "kaafi", "phir", "mujhe", "mera", "meri", "mere", "tak", "liye", "ek", "aur", "and", "then")

    // =====================================================================================================
    // 3. Cleaning and tokens
    // =====================================================================================================
    private val NONWORD = Regex("[^\\p{L}\\p{N} ]")
    private val SPACES = Regex("\\s+")

    private fun rx(p: String) = Regex(p)
    private fun rxi(p: String) = Regex(p, RegexOption.IGNORE_CASE)

    /** Multi-word expressions folded into single vocabulary words before the sentence is cut into tokens. */
    private val PHRASES: List<Pair<Regex, String>> = listOf(
        rx("\\bdisturb mat(?: kar(?:o|na)?)?\\b|\\bmat disturb(?: kar(?:o|na)?)?\\b|\\bdisturb na kare\\b|\\bdont disturb me\\b|\\bdo not disturb me\\b") to "dnd on",
        rx("\\bdo not disturb\\b|\\bdont disturb\\b|\\bdo nt disturb\\b") to "dnd",
        rx("\\bwi ?fi\\b|\\bwai ?fai\\b|\\bwhy fi\\b|\\bvai ?fai\\b|\\bwhy fie\\b") to "wifi",
        rx("\\bblue ?tooth\\b") to "bluetooth",
        rx("\\bflash ?light\\b|\\btorch ?light\\b|\\btorch\\b|\\btourch\\b") to "flashlight",
        rx("\\bhot ?spot\\b") to "hotspot",
        rx("\\bair ?plane\\b|\\baero ?plane\\b|\\bflight mode\\b|\\bhawai jahaz\\b") to "airplane",
        rx("\\bscreen ?shots?\\b|\\bscreen shoot\\b") to "screenshot",
        rx("\\bstop ?watch\\b") to "stopwatch",
        rx("\\bdark (?:mode|theme)\\b|\\bnight theme\\b") to "darkmode",
        rx("\\bbattery saver\\b|\\bpower sav(?:er|ing)\\b|\\bbattery saving\\b|\\bbattery bachao\\b") to "batterysaver",
        rx("\\bauto ?rotat(?:e|ion)\\b|\\bscreen rotation\\b") to "rotation",
        rx("\\bmissed? calls?\\b|\\bmiss calls?\\b|\\bmiss ?calls?\\b") to "missed call",
        rx("\\bsabse (?:zyada|jyada|tez|upar tak)\\b") to "max",
        rx("\\bsabse (?:kam|dheema)\\b") to "min",
        rx("\\bkitne baje\\b|\\bkitna baja\\b|\\bkya time\\b|\\btime kya\\b|\\bkitna time\\b|\\bkya samay\\b|\\bsamay kya\\b|\\bwaqt kya\\b|\\bkitna waqt\\b|\\bwhat(?:s| is)? the time\\b|\\bwhat time\\b") to "timeq",
        rx("\\bkaun ?sa din\\b|\\bkonsa din\\b|\\bkaunsa din\\b|\\bwhat day\\b|\\bwhich day\\b") to "dayq",
        rx("\\baaj (?:ki |ka )?(?:date|tareekh|tarikh)\\b|\\bkya (?:date|tareekh|tarikh)\\b|\\b(?:date|tareekh|tarikh) kya\\b|\\bwhat(?:s| is)? the date\\b|\\btodays? date\\b") to "dateq",
        rx("\\bkitni battery\\b|\\bbattery (?:kitni|kitna|kitne|percent(?:age)?|level|status|bachi|bacha|left|remaining|kya)\\b|\\bhow much battery\\b") to "batteryq",
        rx("\\bkisne (?:mujhe )?(?:call|phone|fon) kiya\\b|\\bwho (?:called|calls)(?: me)?\\b") to "whocalled",
        rx("\\bsabse upar\\b|\\bupar tak\\b") to "top",
        rx("\\bsabse (?:neeche|niche)\\b|\\b(?:neeche|niche) tak\\b") to "bottom",
        rx("\\brecent apps?\\b|\\bpichle apps?\\b") to "recents",
        rx("\\bsplit screen\\b") to "splitscreen",
        rx("\\bphir se\\b|\\bfir se\\b|\\bek baar aur\\b|\\bone more time\\b|\\bonce more\\b|\\bek bar aur\\b") to "again",
        rx("\\buske baad\\b|\\bus ke baad\\b") to "and",
        rx("\\bo clock\\b|\\boclock\\b") to "",
        rx("\\bdo baje\\b") to "2 baje",
        rx("\\bek (?:zara|jara)\\b") to "",
        rx("\\b([ap]) m\\b") to "$1m",
    )

    private val ENGLISH_BE = setOf("is", "are", "was", "were", "be", "been", "being")

    private class Tok(val surf: String, val c: String) {
        val stop: Boolean get() = c.startsWith("_")
    }

    private class Ctx(val keep: String, val low: String, val toks: List<Tok>, val now: Long) {
        val cs: Set<String> = toks.map { it.c }.toSet()
        val core: List<String> = toks.filter { !it.stop }.map { it.c }
        val nums: List<Int> = toks.filter { it.c.isNotEmpty() && it.c.length <= 4 && it.c.all(Char::isDigit) }.map { it.c.toInt() }
        fun has(vararg k: String) = k.any { it in cs }
        /** An English "is / are / was" in the sentence: it is a statement about something, not a command. */
        fun engBe(): Boolean = toks.any { it.surf in ENGLISH_BE }
        /** Every meaningful word of the sentence is one of [allowed] (numbers excepted when [nums] is false). */
        fun only(allowed: Set<String>, numbers: Boolean = false): Boolean =
            core.all { it in allowed || (numbers && it.all(Char::isDigit)) }
        val surfCore: List<String> get() = toks.filter { !it.stop }.map { it.surf }
    }

    // =====================================================================================================
    // 4. Short-term memory: "aur badhao", "undo", "isko band karo"
    // =====================================================================================================
    private class Last(val kind: String, val key: String, val value: String, val at: Long)
    @Volatile private var last: Last? = null
    private const val TOGGLE_MEMORY_MS = 120_000L
    private const val ADJUST_MEMORY_MS = 90_000L

    private val KEY_TO_TOGGLE = mapOf(
        "wifi" to "wifi", "bluetooth" to "bluetooth", "airplane" to "airplane mode", "nfc" to "nfc", "location" to "location", "dnd" to "dnd",
        "flashlight" to "flashlight", "rotation" to "auto rotate", "hotspot" to "hotspot", "battery_saver" to "battery saver", "dark_mode" to "dark mode",
    )

    /** Remembers the control that just ran (call it from where controls run) so a short follow-up can refer to it. */
    fun observe(tool: String, args: Map<String, String>, now: Long = System.currentTimeMillis()) {
        val key = args["key"].orEmpty(); val value = args["value"].orEmpty()
        last = when {
            tool == "system_action" && key == "volume" -> {
                val v = value.substringAfter(':', value)
                when (v) { "up", "down" -> Last("adjust", "volume", v, now); else -> null }
            }
            tool == "system_action" && key == "brightness" -> if (value == "up" || value == "down") Last("adjust", "brightness", value, now) else null
            tool == "system_action" && key in KEY_TO_TOGGLE -> Last("toggle", key, if (value == "on" || value == "off") value else "toggle", now)
            tool == "system_action" && key == "media" -> when (value) { "next", "previous" -> Last("media", value, value, now); "play", "pause" -> Last("toggle", "media", value, now); else -> null }
            tool == "scroll" && args["mode"].isNullOrBlank() -> Last("scroll", args["direction"].orEmpty(), args["direction"].orEmpty(), now)
            else -> last   // unrelated tools keep the older memory
        }
    }

    fun forget() { last = null }

    /**
     * Builds the vocabulary, the regexes and the fuzzy-match index now. Call once from a background thread at app start so the first
     * spoken command (and the early-firing checks that run on every partial transcript) never pay for it.
     */
    fun warmUp() {
        runCatching {
            rewrite("kal subah 9 baje doctor ke paas jana hai yaad dilana", 0L)
            rewrite("awaaz thodi kam kar do", 0L)
            rewrite("volyum badhao", 0L)
            isNumberWord("pachas")
        }
    }

    private fun adjustCmd(target: String, up: Boolean) = (if (up) "increase " else "decrease ") + target
    private fun toggleCmd(key: String, on: Boolean?): String {
        val name = KEY_TO_TOGGLE[key] ?: key
        return when (on) { true -> "turn on $name"; false -> "turn off $name"; null -> "toggle $name" }
    }

    private val UNDO_RX = rx("^(?:please |zara )?(?:undo(?: that| it)?|revert(?: that| it)?|reverse(?: that| it)?|ulta (?:kar do|karo|kardo)|pehle (?:jaisa|wala|jaise)(?: kar do| karo| kardo)?|wapas (?:kar do|karo|kardo)|waisa hi (?:kar do|karo)|jaisa tha waisa(?: kar do| karo)?|cancel that|cancel it|go back to how it was)$")

    private fun contextRule(x: Ctx): String? {
        val l = last ?: return null
        val age = x.now - l.at
        // undo
        if (UNDO_RX.matches(x.low)) return when {
            l.kind == "adjust" && age < ADJUST_MEMORY_MS -> adjustCmd(l.key, l.value != "up")
            l.kind == "toggle" && l.key == "media" && age < TOGGLE_MEMORY_MS -> if (l.value == "play") "pause" else "play"
            l.kind == "toggle" && age < TOGGLE_MEMORY_MS -> toggleCmd(l.key, when (l.value) { "on" -> false; "off" -> true; else -> null })
            l.kind == "scroll" && age < ADJUST_MEMORY_MS -> "scroll " + opposite(l.key)
            else -> null
        }
        val core = x.core
        // again / more / a bit less
        val dirs = core.filter { it == "up" || it == "down" }
        val againWords = setOf("again", "conj", "up", "down", "next", "previous")
        val single = x.toks.size == 1 && x.toks[0].surf !in setOf("again", "more", "louder", "quieter", "higher", "lower", "dobara")
        if (!single && core.isNotEmpty() && core.size <= 3 && core.all { it in againWords } && ("again" in core || "conj" in core || dirs.isNotEmpty() || "next" in core || "previous" in core)) {
            if (l.kind == "adjust" && age < ADJUST_MEMORY_MS) {
                val up = when (dirs.lastOrNull()) { "up" -> true; "down" -> false; else -> l.value == "up" }
                if (dirs.isNotEmpty() || "again" in core || "conj" in core) return adjustCmd(l.key, up)
            }
            if (l.kind == "scroll" && age < ADJUST_MEMORY_MS) {
                val d = when (dirs.lastOrNull()) { "up" -> "up"; "down" -> "down"; else -> l.value }
                return "scroll $d"
            }
            if (l.kind == "media" && age < ADJUST_MEMORY_MS && ("again" in core || "conj" in core || "next" in core || "previous" in core)) {
                val d = if ("previous" in core) "previous" else if ("next" in core) "next" else l.value
                return "$d song"
            }
        }
        // "turn it off", "isko band karo", "band kar do"
        val on = "on" in core || "run" in core
        val off = "off" in core || "stop" in core
        if (on != off && core.all { it in setOf("it", "on", "off", "run", "stop", "put") } && ("it" in core || x.toks.any { it.c == "_do" })) {
            if (l.kind == "toggle" && l.key != "media" && age < TOGGLE_MEMORY_MS) return toggleCmd(l.key, on)
            if (l.kind == "toggle" && l.key == "media" && age < TOGGLE_MEMORY_MS) return if (on) "play" else "pause"
        }
        return null
    }

    private fun opposite(d: String) = when (d) { "up" -> "down"; "down" -> "up"; "left" -> "right"; "right" -> "left"; else -> d }

    // =====================================================================================================
    // 5. The entry point
    // =====================================================================================================
    fun rewrite(spoken: String): String? = rewrite(spoken, System.currentTimeMillis())

    /** Set to false to switch the whole Hindi / Hinglish repair off (the app then behaves exactly as it did without this file). */
    @Volatile var enabled: Boolean = true

    internal fun rewrite(spoken: String, now: Long): String? {
        if (!enabled) return null
        if (spoken.isBlank() || spoken.length > 200) return null
        val romanRaw = toRoman(spoken.trim()).replace("'", "").replace("’", "")
        val fixed = Phonetics.fixLeading(Phonetics.fixWords(romanRaw))
        val keep = fixed.replace(NONWORD, " ").replace(SPACES, " ").trim()
        if (keep.isEmpty() || keep.split(' ').size > 24) return null

        // sentences that carry free text: copied through exactly as typed
        frames(keep)?.let { return it }

        var low = keep.lowercase()
        for ((r, to) in PHRASES) low = r.replace(low, to)
        low = LocalControls.digitize(low.replace(SPACES, " ").trim())
        if (low.isEmpty()) return null
        val toks = low.split(' ').filter { it.isNotEmpty() }.map { w -> Tok(w, canonOf(w)) }
        val x = Ctx(keep, low, toks, now)
        if (x.core.isEmpty()) return null

        contextRule(x)?.let { return it }
        implied(x)?.let { return it }
        if (x.toks.size < 2 && x.core.first() !in SELF_CONTAINED) return null   // one word may be the start of a longer command (partial speech): never act on it

        // never guess through a negation or a two-part request: the AI brain decides those
        if ("not" in x.cs || "conj" in x.cs) return null

        for (rule in RULES) rule(x)?.let { return it }
        return null
    }

    private val SELF_CONTAINED = setOf("whocalled", "timeq", "dateq", "dayq", "batteryq")

    private val RULES: List<(Ctx) -> String?> = listOf(
        { x -> ruleAlarmTimer(x) }, { x -> ruleAdjust(x) }, { x -> ruleRinger(x) }, { x -> ruleToggle(x) }, { x -> ruleMedia(x) }, { x -> ruleInfo(x) },
        { x -> ruleNotifications(x) }, { x -> ruleCameraCalls(x) }, { x -> ruleNavigation(x) }, { x -> ruleSettings(x) }, { x -> ruleSearch(x) },
        { x -> ruleOpen(x) }, { x -> ruleCall(x) },
    )

    // =====================================================================================================
    // 6. Sentences with free text (name + message, reminders)
    // =====================================================================================================
    private val POSSESSIVE = rxi("^(?:meri|mera|mere|my|apni|apna|apne)\\s+")
    private const val MEDIA_NOUNS = "photo|photos|pic|pics|picture|pictures|image|video|screenshot|selfie|tasveer"
    private val MSG_VERB = "(?:karo|kar do|kardo|bhejo|bhej do|bhejdo|bhejna|bhej dena|bhej de|send karo|send kar do|send kardo)"
    private val SEND_VERB = "(?:bhejo|bhej do|bhejdo|bhejna|bhej dena|bhej de|likho|likh do|likhdo|likh dena|send karo|send kar do|send kardo|karo send)"
    private val F_MSG_NAME = rxi("^(.+?)\\s+(?:ko|ke liye)\\s+(?:(?:ek|ye|yeh|a)\\s+)?(?:(?:whatsapp|wa)\\s+(?:pe\\s+|par\\s+|per\\s+|me\\s+|mein\\s+)?)?(?:message|msg|massage|mesage|sms|text)\\s+$MSG_VERB(?:\\s+(.+))?$")
    private val F_MSG_BODY = rxi("^(.+?)\\s+ko\\s+(?:(?:whatsapp|wa)\\s+(?:pe\\s+|par\\s+|per\\s+|me\\s+|mein\\s+)?)?(.+?)\\s+$SEND_VERB$")
    private val F_SEND_EN = rxi("^(?:send|bhejo)\\s+(?:a\\s+|an\\s+)?(?:message|msg|text|massage)\\s+(?:to\\s+|at\\s+|for\\s+)?(.+?)\\s+(?:saying|that says|and say|say|ki|ke)\\s+(.+)$")
    private val F_TELL_EN = rxi("^(?:tell|inform|let)\\s+(.+?)\\s+(?:that|know that)\\s+(.+)$")
    private val F_TELL_HI = rxi("^(.+?)\\s+ko\\s+(?:bol|bolo|keh|kaho|bata|batao|bol do|keh do|bata do|likh do|likho)\\s+(?:ki|ke)\\s+(.+)$")
    private val F_MEDIA_TO = rxi("^(?:(?:mujhe|ek)\\s+)?(.+?)\\s+ko\\s+(?:(?:meri|mera|ek|apni|apna|last|latest)\\s+)*($MEDIA_NOUNS)\\s+$SEND_VERB$")
    private val F_REMIND_HI = rxi("^(?:mujhe |mereko |mujhko |mera )?(.+?)\\s+(?:yaad dila(?:o|na|dena|do|dijiye|dijiyega)|yad dila(?:o|na|dena|do)|remind (?:karo|kar do|kardo|karna))$")
    private val F_REMIND_HI2 = rxi("^(?:reminder|remind) (?:laga do|lagao|set karo|set kar do|banao|bana do|lagado) (.+)$")
    private val F_REMIND_EN = rxi("^remind me ((?:at \\d{1,2}(?: \\d{2})?(?: ?[ap]m)?|in (?:\\d+|an?) \\w+|tomorrow(?: (?:morning|evening|night|afternoon))?(?: at \\d{1,2}(?: \\d{2})?(?: ?[ap]m)?)?|today(?: at \\d{1,2}(?: \\d{2})?(?: ?[ap]m)?)?|tonight)) (?:to |about |that )?(.+)$")

    private fun cleanName(n: String): String = n.trim().replace(POSSESSIVE, "").trim()

    private fun frames(keep: String): String? {
        F_MEDIA_TO.find(keep)?.let { m -> return "send ${m.groupValues[2].lowercase()} to ${cleanName(m.groupValues[1])}" }
        F_MSG_NAME.find(keep)?.let { m ->
            val body = m.groupValues[2].trim()
            return "message ${cleanName(m.groupValues[1])}" + if (body.isNotEmpty()) " $body" else ""
        }
        F_SEND_EN.find(keep)?.let { m -> return "message ${cleanName(m.groupValues[1])} ${m.groupValues[2].trim()}" }
        F_TELL_HI.find(keep)?.let { m -> return "message ${cleanName(m.groupValues[1])} ${m.groupValues[2].trim()}" }
        F_TELL_EN.find(keep)?.let { m -> return "message ${cleanName(m.groupValues[1])} ${m.groupValues[2].trim()}" }
        F_MSG_BODY.find(keep)?.let { m ->
            val body = m.groupValues[2].trim()
            val name = cleanName(m.groupValues[1])
            if (name.isEmpty() || name.split(' ').size > 4 || body.isEmpty()) return null
            if (body.lowercase() in setOf("call", "phone")) return null
            return "message $name $body"
        }
        F_REMIND_EN.find(keep)?.let { m -> return "remind me to ${m.groupValues[2].trim()} ${m.groupValues[1].trim()}" }
        (F_REMIND_HI.find(keep) ?: F_REMIND_HI2.find(keep))?.let { m ->
            val (task, whenEn) = splitWhen(m.groupValues[1])
            if (task.isNotBlank() && whenEn.isNotBlank()) return "remind me to ${task.trim()} $whenEn"
        }
        return null
    }

    private fun hindiNum(w: String): Int? = w.toIntOrNull() ?: LEX[w.lowercase()]?.toIntOrNull()

    private fun ampm(period: String?, h: Int): String = when (period) {
        "morning" -> "am"
        "afternoon" -> "pm"
        "evening" -> if (h < 12) "pm" else "pm"
        "night" -> if (h == 12) "am" else if (h in 6..11) "pm" else "am"
        else -> ""
    }

    // compiled once (they used to be rebuilt on every reminder sentence)
    private const val PERIOD_ALT = "(subah|shaam|raat|dopahar|savere|morning|evening|night|afternoon)"
    private val IN_RX = rx("\\s(\\d+|ek|do|teen|char|paanch|das|bees|chalis|pachas)\\s*(minute|minat|min|mint|ghante|ghanta|hour|din|day)s?\\s+(?:baad|me|mein|ke baad)\\s")
    private val DAY_RX = rx("\\s(aaj|kal|parso|today|tomorrow)(?:\\s+$PERIOD_ALT)?(?:\\s+(?:ko\\s+)?(\\d{1,2})(?:\\s+(\\d{2}))?\\s*(?:baje|am|pm)?)?\\s")
    private val PER_RX = rx("\\s$PERIOD_ALT(?:\\s+ko)?\\s+(\\d{1,2})(?:\\s+(\\d{2}))?\\s*baje\\s")
    private val BAJE_RX = rx("\\s(\\d{1,2})(?:\\s+(\\d{2}))?\\s*baje\\s")

    /** Hindi/Hinglish time words -> the English tail the reminder matcher understands, plus the words that are left over (the task). */
    private fun splitWhen(body: String): Pair<String, String> {
        val b = " " + body.lowercase().replace(SPACES, " ").trim() + " "
        fun period(p: String?): String? = p?.let { LEX[it] }
        IN_RX.find(b)?.let { m ->
            val n = if (m.groupValues[1] == "do") 2 else (hindiNum(m.groupValues[1]) ?: return@let)
            val u = when (m.groupValues[2]) { "minute", "minat", "min", "mint" -> "minutes"; "ghante", "ghanta", "hour" -> "hours"; else -> "days" }
            return b.replace(m.value, " ").trim() to "in $n $u"
        }
        DAY_RX.find(b)?.let { m ->
            val day = when (m.groupValues[1]) { "aaj", "today" -> "today"; "kal", "tomorrow" -> "tomorrow"; else -> "day after tomorrow" }
            val h = m.groupValues[3].toIntOrNull()
            val mi = m.groupValues[4]
            val ap = period(m.groupValues[2].ifBlank { null }).let { ampm(it, h ?: 0) }
            val at = if (h != null) " at $h" + (if (mi.isNotEmpty()) " $mi" else "") + (if (ap.isNotEmpty()) " $ap" else "") else ""
            return b.replace(m.value, " ").trim() to (day + at)
        }
        PER_RX.find(b)?.let { m ->
            val h = m.groupValues[2].toInt()
            val ap = ampm(period(m.groupValues[1]), h)
            return b.replace(m.value, " ").trim() to ("at $h" + (if (m.groupValues[3].isNotEmpty()) " ${m.groupValues[3]}" else "") + (if (ap.isNotEmpty()) " $ap" else ""))
        }
        BAJE_RX.find(b)?.let { m ->
            return b.replace(m.value, " ").trim() to ("at ${m.groupValues[1]}" + (if (m.groupValues[2].isNotEmpty()) " ${m.groupValues[2]}" else ""))
        }
        return body to ""
    }

    // =====================================================================================================
    // 7. Implied needs: "it is too dark", "I can't hear", "I am in a meeting"
    //    Only reversible controls are ever chosen this way.
    // =====================================================================================================
    private fun implied(x: Ctx): String? {
        val c = x.cs
        val core = x.core
        if (core.size > 9) return null
        val screenWord = x.has("screen", "phone", "brightness")
        // cannot hear / no sound
        if (x.has("hear") && x.has("not")) return "increase volume"
        if (x.has("volume") && x.has("not") && x.has("come")) return "increase volume"
        if (x.has("volume") && x.has("not") && core.size <= 3 && !x.has("down", "up", "off", "on", "run", "stop")) return "increase volume"
        if (x.has("ears") && x.has("hurt")) return "decrease volume"
        // too dark / cannot see / eyes hurt
        if (x.has("dark") && !x.has("darkmode") && !x.has("not") && ("_be" in c || "_very" in c || core.size <= 2)) {
            return if (screenWord) "increase brightness" else "turn on flashlight"
        }
        if (x.has("see") && x.has("not") && x.only(setOf("see", "not", "screen", "phone", "kuch", "dark", "dim", "brightness"))) {
            return if (x.has("dark") || !screenWord) "turn on flashlight" else "increase brightness"
        }
        if (x.has("eyes") && x.has("hurt")) return "decrease brightness"
        // meetings
        if (x.has("meeting") && core.all { it in setOf("meeting", "phone", "am") } && core.size <= 3 && ("_be" in c || "_m" in c || x.toks.any { it.surf in setOf("in", "mein", "me", "hoon", "hu", "am", "im") })) return "vibrate"
        // battery running out
        if (x.has("battery") && x.has("drain") && !x.has("not")) return "turn on battery saver"
        if (x.has("battery") && x.has("down") && ("_be" in c || "_very" in c) && core.size <= 3) return "battery"
        // storage full
        if (x.has("storage") && (x.has("kitna", "what", "kya", "drain", "max", "left", "tell", "show") || "_be" in c) && !x.has("not") && x.only(setOf("storage", "kitna", "what", "kya", "drain", "max", "left", "tell", "show", "phone", "down", "remain"))) return "how much storage is left"
        // no internet
        if (x.has("internet") && (x.has("not") || x.has("down")) && x.only(setOf("internet", "not", "down", "wifi", "phone", "come", "slow", "work"))) return "open internet settings"
        return null
    }

    // =====================================================================================================
    // 8. Rules over the understood words (word order, language mix and extra words do not matter)
    // =====================================================================================================
    private val DIR_VERB_SURFACE = setOf("increase", "increse", "inkrease", "incress", "raise", "badhao", "badha", "badhana", "badhado", "bdhao", "barhao", "barha", "badao", "bhadao", "badhaao",
        "decrease", "decrese", "dicrease", "dekrease", "decress", "reduce", "reduse", "lower", "ghatao", "ghata", "ghatana", "ghatado", "kamao")
    private val IMPERATIVE_SURFACE = setOf("set", "make", "turn", "put", "switch", "keep", "rakho", "kar", "karo")

    private fun ruleAdjust(x: Ctx): String? {
        val target = when {
            x.has("volume") && !x.has("brightness") -> "volume"
            x.has("brightness") && !x.has("volume") -> "brightness"
            else -> return null
        }
        val stream = if (target == "volume") when {
            x.has("ring") -> "ring "; x.has("alarm") -> "alarm "; x.has("notification") -> "notification "; x.has("call") -> "call "; else -> ""
        } else ""
        val allowed = setOf(target, "up", "down", "max", "min", "ring", "alarm", "notification", "call", "off", "on", "run", "stop", "gana", "phone", "screen", "put", "percent", "it")
        if (!x.only(allowed, numbers = true)) return null
        val dirs = x.core.filter { it == "up" || it == "down" }
        val numbers = x.nums
        // mute / unmute by sound off / on
        if (target == "volume" && dirs.isEmpty() && numbers.isEmpty() && !x.has("max", "min")) {
            if (x.has("off", "stop")) return "mute"
            if (x.has("on", "run")) return "unmute"
            return null
        }
        if (numbers.isNotEmpty()) {
            if (dirs.isNotEmpty() || numbers.size != 1) return null
            val n = numbers[0].coerceIn(0, 100)
            return if (target == "volume") "set ${stream}volume to $n" else "set brightness to $n"
        }
        if (x.has("max")) return if (target == "volume") "set ${stream}volume to max" else "set brightness to max"
        if (x.has("min")) return if (target == "volume") "set ${stream}volume to min" else "set brightness to min"
        if (dirs.isEmpty()) return null
        val dirVerb = x.toks.any { it.surf in DIR_VERB_SURFACE }
        val imperative = dirVerb || x.toks.any { it.c == "_do" || it.surf in IMPERATIVE_SURFACE }
        val complaint = !imperative && (x.has("_be") || x.has("_very"))
        var up = dirs.last() == "up"
        if (complaint) up = !up
        // "loud" / "bright" only mean "turn it up" when nothing else gave a direction
        return if (target == "volume") adjustCmd(stream + "volume", up) else adjustCmd("brightness", up)
    }

    private fun ruleRinger(x: Ctx): String? {
        if (!x.only(setOf("silent", "vibrate", "normal", "phone", "ring", "on", "off", "run", "stop", "put", "screen"))) return null
        val off = x.has("off", "stop")
        return when {
            x.has("silent") -> if (off) "normal" else "silent"
            x.has("vibrate") -> if (off) "normal" else "vibrate"
            x.has("normal") -> "normal"
            x.has("ring") && off -> "silent"
            else -> null
        }
    }

    private val TOGGLE_NAMES = linkedMapOf(
        "wifi" to "wifi", "bluetooth" to "bluetooth", "flashlight" to "flashlight", "hotspot" to "hotspot", "airplane" to "airplane mode",
        "location" to "location", "dnd" to "dnd", "rotation" to "auto rotate", "nfc" to "nfc", "darkmode" to "dark mode", "batterysaver" to "battery saver",
    )

    private fun ruleToggle(x: Ctx): String? {
        val keys = TOGGLE_NAMES.keys.filter { it in x.cs }
        if (keys.size != 1) return null
        val k = keys[0]
        if (!x.only(setOf(k, "on", "off", "run", "stop", "put", "it", "phone", "kya", "screen", "tell", "show", "what", "open"))) return null
        val on = x.has("on", "run") || (x.has("put") && !x.has("off", "stop"))
        val off = x.has("off", "stop")
        if (on && off) return null
        val name = TOGGLE_NAMES.getValue(k)
        val asking = x.has("kya", "what") || x.keep.endsWith("?") || x.toks.firstOrNull()?.surf == "is"
        if (asking && (k == "wifi" || k == "bluetooth") && on) return "is $name on"
        if (x.has("open") || x.has("tell", "show")) return null
        return when {
            on -> "turn on $name"
            off -> "turn off $name"
            else -> null
        }
    }

    private fun ruleMedia(x: Ctx): String? {
        val music = x.has("gana")
        if (music && x.has("next") && x.only(setOf("gana", "next", "run", "put", "play", "on"))) return "next song"
        if (music && x.has("previous") && x.only(setOf("gana", "previous", "run", "put", "play", "on"))) return "previous song"
        if (music && x.has("off", "stop", "pause") && x.only(setOf("gana", "off", "stop", "pause", "put"))) return "pause"
        if (music && x.has("on", "run", "play", "put") && x.only(setOf("gana", "on", "run", "play", "put"))) return "play music"
        if (!music && x.core.size == 1 && (x.has("next") || x.has("previous")) && x.toks.any { it.surf in setOf("agla", "agli", "agle", "pichla", "pichli", "pichle", "badlo", "badal") }) {
            return if (x.has("next")) "next song" else "previous song"
        }
        return null
    }

    private fun ruleInfo(x: Ctx): String? {
        val c = x.cs
        val askish = setOf("kya", "kitna", "what", "tell", "show", "read")
        if ("timeq" in c && x.only(setOf("timeq", "kya", "tell", "show", "what", "kitna"))) return "what time is it"
        if (x.has("time") && x.has("kya", "kitna", "tell", "show", "what") && x.only(setOf("time") + askish)) return "what time is it"
        if ("dateq" in c && x.only(setOf("dateq", "kya", "tell", "show", "what", "today"))) return "what is the date"
        if ("dayq" in c && x.only(setOf("dayq", "kya", "tell", "show", "what", "today"))) return "what day is it"
        if (x.has("date") && x.has("kya", "tell", "show", "what") && x.only(setOf("date", "today") + askish)) return "what is the date"
        if ("batteryq" in c && x.only(setOf("batteryq", "kya", "tell", "show", "what", "kitna", "battery"))) return "battery"
        if (x.has("battery") && x.has("kya", "kitna", "tell", "show", "what") && x.only(setOf("battery") + askish)) return "battery"
        if (x.has("charging") && x.only(setOf("charging", "kya", "phone", "put", "on", "run", "what"))) return "is my phone charging"
        if (x.has("storage") && x.has("kitna", "kya", "tell", "show", "what") && x.only(setOf("storage", "phone", "remain") + askish)) return "how much storage is left"
        if ("whocalled" in c && x.only(setOf("whocalled", "tell", "show", "kya"))) return "who called me"
        if (x.has("missed") && x.has("call") && x.has("show", "tell", "read", "kya", "what") && x.only(setOf("missed", "call", "show", "tell", "read", "kya", "what"))) return "show missed calls"
        if (x.has("call") && x.has("history", "log", "recents") && x.only(setOf("call", "history", "log", "recents", "show", "tell", "read"))) return "recent calls"
        if (x.has("message") && x.has("read", "show", "tell") && x.only(setOf("message", "read", "show", "tell", "kya", "text", "sms", "new")) && !x.has("send")) return "read my texts"
        if (x.has("sms") && x.has("read", "show", "tell") && x.only(setOf("sms", "message", "read", "show", "tell", "kya", "text"))) return "read my texts"
        if (x.has("schedule") && x.has("show", "tell", "read", "kya", "what") && x.only(setOf("schedule", "show", "tell", "read", "kya", "what", "today", "tomorrow"))) {
            val day = when { x.has("today") -> " today"; x.has("tomorrow") -> " tomorrow"; else -> "" }
            return "show my schedule$day"
        }
        return null
    }

    private fun ruleNotifications(x: Ctx): String? {
        if (!x.has("notification")) return null
        if (!x.only(setOf("notification", "show", "open", "read", "tell", "clear", "put", "run", "off", "stop", "screen", "phone"))) return null
        return when {
            x.has("clear") -> "clear notifications"
            x.has("read", "tell") -> "read notifications"
            x.has("show", "open", "run", "put") -> "notifications"
            else -> null
        }
    }

    private fun ruleCameraCalls(x: Ctx): String? {
        val c = x.cs
        // camera
        if ((x.has("photo") || x.has("selfie")) && x.has("take", "click") && !x.has("send") && x.only(setOf("photo", "selfie", "take", "click", "put", "camera", "phone", "record"), numbers = true)) {
            return if (x.has("selfie")) "take a selfie" else "take a photo"
        }
        if (x.has("video") && x.has("record", "take") && !x.has("send") && x.only(setOf("video", "record", "take", "put", "phone", "camera"), numbers = true)) return "record a video"
        // answering, hanging up, speaker, redial
        if ((x.has("pick") || x.has("wake")) && x.has("call", "phone") && x.only(setOf("pick", "wake", "call", "phone", "put", "up"))) return "answer the call"
        val hangWord = x.toks.any { it.surf in setOf("kaato", "kaat", "cut", "reject", "decline", "disconnect", "rakh", "rakho") }
        if (x.has("call", "phone") && (hangWord || (x.has("call") && x.core == listOf("call", "off")))) return "hang up"
        if (x.has("speaker") && x.only(setOf("speaker", "on", "off", "run", "stop", "put", "phone"))) {
            if (x.has("on", "run", "put") && !x.has("off", "stop")) return "speaker on"
            if (x.has("off", "stop") && !x.has("on", "run", "put")) return "speaker off"
        }
        if (x.has("call") && x.has("back") && x.only(setOf("call", "back", "go"))) return "call back"
        if (x.toks.any { it.surf == "redial" } || (x.has("call") && x.has("again") && x.only(setOf("call", "again", "phone")))) return "redial"
        return null
    }

    private fun ruleNavigation(x: Ctx): String? {
        val c = x.cs
        val core = x.core
        val dirsAll = setOf("up", "down", "left", "right")
        // scroll / swipe
        if (x.has("scroll") && x.only(setOf("scroll", "up", "down", "left", "right", "top", "bottom", "go", "put", "tell"))) {
            if (x.has("top")) return "scroll to top"
            if (x.has("bottom")) return "scroll to bottom"
            val d = core.lastOrNull { it in dirsAll } ?: return null
            val surf = x.toks.firstOrNull { it.c == "scroll" }?.surf.orEmpty()
            return if (surf.startsWith("sw")) "swipe $d" else "scroll $d"
        }
        if (x.has("go") && core.size == 2 && (x.has("down") || x.has("up")) && x.toks.any { it.surf in setOf("neeche", "niche", "nicche", "upar", "uper", "ooper") }) return "scroll " + core.first { it == "up" || it == "down" }
        // nav
        if (x.has("back") && x.only(setOf("back", "go", "put")) ) return "back"
        if (x.has("home") && x.only(setOf("home", "go", "put")) && (x.has("go") || x.toks.any { it.surf == "home" })) return if (x.has("go") || x.has("put")) "home" else null
        if (x.has("recents") && x.only(setOf("recents", "show", "open", "put"))) return "recents"
        if (x.has("splitscreen") && x.only(setOf("splitscreen", "put", "run", "on", "open"))) return "split screen"
        if (x.has("lock") && x.only(setOf("lock", "screen", "phone", "put"))) return "lock screen"
        if (x.has("screen") && x.has("off", "stop") && x.only(setOf("screen", "off", "stop", "phone", "put"))) return "screen off"
        if (x.has("screenshot") && x.only(setOf("screenshot", "take", "put", "phone", "screen"))) return "screenshot"
        if (x.has("refresh") && x.only(setOf("refresh", "screen", "page", "put"))) return "refresh"
        // clipboard
        if (x.has("copy") && x.core.size <= 2) return "copy"
        if (x.has("paste") && x.core.size <= 2) return "paste"
        if (x.has("select") && x.toks.any { it.surf in setOf("sab", "saare", "sare", "all", "sabko") } && x.core.size <= 3) return "select all"
        // tap by name
        if (x.toks.any { it.surf in TAPW } && !x.has("photo", "selfie") && !x.engBe()) {
            val name = x.toks.filter { !it.stop && it.c != "tap" && it.c != "click" && it.c != "put" }.map { it.surf }
            if (name.isNotEmpty() && name.size <= 4 && name.none { it.lowercase() in setOf("kyun","kyu","kyon","nahi","nahin","why","क्यों","नहीं") }) return "tap " + name.joinToString(" ")
        }
        return null
    }

    private val PAGE_OF = mapOf(
        "wifi" to "wifi", "bluetooth" to "bluetooth", "airplane" to "airplane", "volume" to "sound", "brightness" to "display", "screen" to "display", "battery" to "battery",
        "location" to "location", "app" to "apps", "storage" to "storage", "language" to "language", "internet" to "internet", "security" to "security", "vpn" to "vpn",
        "accessibility" to "accessibility", "nfc" to "nfc", "date" to "date", "time" to "date", "developer" to "developer", "about" to "about",
    )

    private fun ruleSettings(x: Ctx): String? {
        if (!x.has("settings")) return null
        val pages = x.core.filter { it in PAGE_OF }
        val rest = x.core.filter { it !in PAGE_OF && it != "settings" && it != "open" && it != "run" && it != "show" && it != "put" && it != "go" && it != "phone" }
        if (rest.isNotEmpty() || pages.size > 1) return null
        if (!x.has("open", "run", "show", "go", "put")) return null
        return if (pages.isEmpty()) "open settings" else "open ${PAGE_OF.getValue(pages[0])} settings"
    }

    private fun ruleAlarmTimer(x: Ctx): String? {
        if (x.has("volume")) return null
        val c = x.cs
        // stopwatch
        if (x.has("stopwatch") && x.only(setOf("stopwatch", "on", "run", "put", "off", "stop", "open"))) {
            return if (x.has("off", "stop")) "stop stopwatch" else "start stopwatch"
        }
        // timer
        if (x.has("timer")) {
            if (x.has("off", "stop", "cancel", "clear") && x.only(setOf("timer", "off", "stop", "cancel", "clear", "put"))) return "stop timer"
            val unit = listOf("second", "minute", "hour").firstOrNull { it in c }
            val allowed = setOf("timer", "second", "minute", "hour", "put", "on", "run", "half", "dedh", "dhai", "tell")
            if (unit != null && x.only(allowed, numbers = true)) {
                val n = x.nums.firstOrNull()
                if (n != null) return "set a $n $unit timer"
                if (unit == "hour" && x.has("half")) return "set a 30 minute timer"
                if (unit == "hour" && x.has("dedh")) return "set a 90 minute timer"
                if (unit == "hour" && x.has("dhai")) return "set a 150 minute timer"
            }
            return null
        }
        // alarm
        val wakeAlarm = x.has("wake") && x.nums.isNotEmpty() && !x.has("call", "phone")
        if (x.has("alarm") || wakeAlarm) {
            if (x.has("off", "stop", "cancel", "clear") && x.only(setOf("alarm", "off", "stop", "cancel", "clear", "put"))) return "cancel alarm"
            val allowed = setOf("alarm", "wake", "put", "morning", "afternoon", "evening", "night", "am", "pm", "half", "quarter", "threeq", "tomorrow", "today", "on", "run", "tell")
            if (!x.only(allowed, numbers = true)) return null
            val nums = x.nums
            if (nums.isEmpty() || nums.size > 2) return null
            var h = nums[0]
            var m = nums.getOrNull(1) ?: 0
            if (x.has("half")) m = 30
            if (x.has("quarter")) m = 15
            if (x.has("threeq")) { h = if (h <= 1) 12 else h - 1; m = 45 }
            if (h !in 0..24 || m !in 0..59) return null
            val period = listOf("morning", "afternoon", "evening", "night").firstOrNull { it in c }
            val ap = when {
                "am" in c -> "am"
                "pm" in c -> "pm"
                else -> ampm(period, h)
            }
            val mm = if (m == 0) "" else " %02d".format(m)
            return "set alarm for $h$mm" + if (ap.isNotEmpty()) " $ap" else ""
        }
        return null
    }

    private val SITES = setOf("youtube", "spotify", "amazon", "flipkart", "wikipedia", "maps")
    /** Hindi joining words and polite fillers that are never part of a search phrase or a contact name. */
    private val QDROP = setOf("pe", "par", "per", "pr", "ko", "ke", "ka", "ki", "liye", "baare", "bare", "mein", "me", "se", "karo", "kar", "kro", "kardo", "kijiye", "dena", "do", "de",
        "please", "plz", "pls", "kindly", "zara", "jara", "thoda", "bhai", "yaar", "vani", "hey", "ok", "okay", "mujhe", "mere", "mera", "meri", "my", "ab", "abhi", "jaldi", "ek", "batao", "dikhao", "lagao", "chalao", "hai", "na")
    private val HINDI_AUX = setOf("ko", "se", "lagao", "laga", "lagado", "karo", "kar", "kro", "kardo", "kijiye", "kariye", "milao", "mila", "karao", "karwao", "dena", "do")
    private val TAPW = setOf("tap", "dabao", "daba", "dabana", "dabado", "click", "touch")
    private val VERB_C = setOf("search", "play", "run", "put", "tell", "show", "go", "navigate", "call", "talk", "phone", "open", "send", "read")

    private fun phrase(x: Ctx, extraDrop: Set<String> = emptySet()): List<String> =
        x.toks.filter { it.surf !in QDROP && it.surf !in SITES && it.surf !in extraDrop && it.c !in VERB_C && it.c != "_do" && it.c != "_be" }.map { it.surf }

    private fun ruleSearch(x: Ctx): String? {
        if (x.has("navigate")) {
            val place = phrase(x, setOf("map", "maps"))
            return if (place.isNotEmpty() && place.size <= 6) "navigate to " + place.joinToString(" ") else null
        }
        val site = x.toks.firstOrNull { it.surf in SITES }?.surf
        if (!x.has("search") && !(x.has("play") && site != null)) return null
        if (x.engBe()) return null
        val q = phrase(x)
        if (q.isEmpty() || q.size > 10) return null
        val query = q.joinToString(" ")
        return when (site) {
            null -> "search $query"
            "maps" -> "navigate to $query"
            "spotify" -> "play $query on spotify"
            "youtube" -> "search $query on youtube"
            else -> "search $query on $site"
        }
    }

    private val CONTROL_NOUNS = setOf(
        "volume", "brightness", "wifi", "bluetooth", "flashlight", "hotspot", "airplane", "location", "dnd", "rotation", "nfc", "darkmode", "batterysaver", "time", "date", "battery",
        "alarm", "timer", "stopwatch", "screenshot", "gana", "notification", "message", "sms", "silent", "vibrate", "normal", "speaker", "schedule",
        "scroll", "tap", "lock", "back", "home", "next", "previous", "pause", "copy", "paste", "refresh", "recents", "splitscreen", "storage", "charging", "undo",
        "again", "take", "record", "clear", "cancel", "up", "down", "left", "right", "max", "min", "top", "bottom", "wake", "pick", "ring", "dark", "see", "hear", "eyes", "ears",
    )

    private fun ruleOpen(x: Ctx): String? {
        if (!x.has("open") && !x.has("run")) return null
        val name = x.toks.filter { !it.stop && it.c != "open" && it.c != "run" && it.c != "on" && it.c != "put" && it.c != "go" && it.surf !in QDROP }
        if (name.isEmpty() || name.size > 2 || x.engBe()) return null
        if (name.any { it.c in VERB_C }) return null
        return "open " + name.joinToString(" ") { it.surf }
    }

    private fun ruleCall(x: Ctx): String? {
        val talk = x.has("talk") && x.toks.any { it.surf == "se" }
        val phoneVerb = x.has("phone") && x.toks.any { it.surf == "ko" } && (x.has("put") || x.has("_do"))
        if (!x.has("call") && !talk && !phoneVerb) return null
        // plain English "call <name>" is the normal matcher's job; this rule is for Hindi / Hinglish phrasing
        if (!x.toks.any { it.surf in HINDI_AUX }) return null
        if (x.has("back", "again", "missed", "history", "log", "speaker", "volume", "whocalled", "message", "send", "video", "pick", "wake")) return null
        val name = x.toks.filter { !it.stop && it.c !in VERB_C && it.c != "call" && it.c != "talk" && it.surf !in QDROP }
        if (name.isEmpty() || name.size > 3) return null
        if (name.any { it.c in CONTROL_NOUNS }) return null
        return "call " + name.joinToString(" ") { it.surf }
    }
}
