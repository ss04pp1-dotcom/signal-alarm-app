package com.signal.receiver.ui.kid.islamic.data

/**
 * Full 114-surah index for the Quran tab (v1.22.30).
 *
 * GENERATED FILE — scripts/gen_surah_index.py builds it from
 * api.alquran.cloud/v1/surah (ayah counts + Meccan/Medinan) merged with
 * the bundled-text names; do not hand-edit the entries.
 *
 * 27 surahs ship their full Arabic+Bengali text inside the APK
 * ([bundled] == true — Al-Fatiha + the most-recited Juz 'Amma set);
 * the remaining 87 stream from api.alquran.cloud on first open and are
 * then cached on-device (QuranCloudSource), so the app itself stays
 * small while every surah reads the same offline after one download.
 * The Ayatul-Kursi excerpt is NOT part of this index — it is pinned on
 * the list as its own card and opens via AYATUL_KURSI_ROUTE.
 */
data class SurahIndexEntry(
    val number: Int,        // 1..114
    val nameAr: String,     // short Arabic name, e.g. البقرة
    val nameBn: String,     // Bengali display name, e.g. সূরা আল-বাকারা
    val meaningBn: String,  // Bengali meaning of the name
    val ayahCount: Int,     // authoritative count (sums to 6236)
    val meccan: Boolean,    // Meccan == true, Medinan == false
    val bundled: Boolean,   // full text ships in the APK
)

/** Ordered 1..114 — the complete surah index shown on the Quran tab. */
val surahIndex: List<SurahIndexEntry> = listOf(
    SurahIndexEntry(1, "الفاتحة", "সূরা আল-ফাতিহা", "সূচনা", 7, true, true),
    SurahIndexEntry(2, "البقرة", "সূরা আল-বাকারা", "গাভী", 286, false, false),
    SurahIndexEntry(3, "آل عمران", "সূরা আলে-ইমরান", "ইমরানের পরিবার", 200, false, false),
    SurahIndexEntry(4, "النساء", "সূরা আন-নিসা", "নারীগণ", 176, false, false),
    SurahIndexEntry(5, "المائدة", "সূরা আল-মায়িদা", "খাদ্যভর্তি থালা", 120, false, false),
    SurahIndexEntry(6, "الأنعام", "সূরা আল-আনআম", "গবাদি পশু", 165, true, false),
    SurahIndexEntry(7, "الأعراف", "সূরা আল-আরাফ", "উঁচু স্থান", 206, true, false),
    SurahIndexEntry(8, "الأنفال", "সূরা আল-আনফাল", "যুদ্ধলব্ধ সম্পদ", 75, false, false),
    SurahIndexEntry(9, "التوبة", "সূরা আত-তাওবা", "অনুশোচনা", 129, false, false),
    SurahIndexEntry(10, "يونس", "সূরা ইউনুস", "নবী ইউনুস", 109, true, false),
    SurahIndexEntry(11, "هود", "সূরা হুদ", "নবী হুদ", 123, true, false),
    SurahIndexEntry(12, "يوسف", "সূরা ইউসুফ", "নবী ইউসুফ", 111, true, false),
    SurahIndexEntry(13, "الرعد", "সূরা আর-রাদ", "বজ্র", 43, false, false),
    SurahIndexEntry(14, "إبراهيم", "সূরা ইবরাহীম", "নবী ইবরাহীম", 52, true, false),
    SurahIndexEntry(15, "الحجر", "সূরা আল-হিজর", "পাথুরে ভূমি", 99, true, false),
    SurahIndexEntry(16, "النحل", "সূরা আন-নাহল", "মধুমক্ষিকা", 128, true, false),
    SurahIndexEntry(17, "الإسراء", "সূরা আল-ইসরা", "রাত্রিভ্রমণ", 111, true, false),
    SurahIndexEntry(18, "الكهف", "সূরা আল-কাহফ", "গুহা", 110, true, false),
    SurahIndexEntry(19, "مريم", "সূরা মারইয়াম", "মারইয়াম", 98, true, false),
    SurahIndexEntry(20, "طه", "সূরা ত্ব-হা", "ত্ব-হা", 135, true, false),
    SurahIndexEntry(21, "الأنبياء", "সূরা আল-আম্বিয়া", "নবীগণ", 112, true, false),
    SurahIndexEntry(22, "الحج", "সূরা আল-হাজ্জ", "হজ্জ", 78, false, false),
    SurahIndexEntry(23, "المؤمنون", "সূরা আল-মুমিনুন", "মুমিনগণ", 118, true, false),
    SurahIndexEntry(24, "النور", "সূরা আন-নূর", "আলো", 64, false, false),
    SurahIndexEntry(25, "الفرقان", "সূরা আল-ফুরকান", "পার্থক্যকারী", 77, true, false),
    SurahIndexEntry(26, "الشعراء", "সূরা আশ-শুআরা", "কবিগণ", 227, true, false),
    SurahIndexEntry(27, "النمل", "সূরা আন-নামল", "পিঁপড়া", 93, true, false),
    SurahIndexEntry(28, "القصص", "সূরা আল-কাসাস", "কাহিনী", 88, true, false),
    SurahIndexEntry(29, "العنكبوت", "সূরা আল-আনকাবুত", "মাকড়সা", 69, true, false),
    SurahIndexEntry(30, "الروم", "সূরা আর-রূম", "রোমান", 60, true, false),
    SurahIndexEntry(31, "لقمان", "সূরা লুকমান", "হিকমতওয়ালা লুকমান", 34, true, false),
    SurahIndexEntry(32, "السجدة", "সূরা আস-সাজদা", "সিজদা", 30, true, false),
    SurahIndexEntry(33, "الأحزاب", "সূরা আল-আহযাব", "সম্মিলিত বাহিনী", 73, false, false),
    SurahIndexEntry(34, "سبأ", "সূরা সাবা", "সাবা জাতি", 54, true, false),
    SurahIndexEntry(35, "فاطر", "সূরা ফাতির", "সৃষ্টিকর্তা", 45, true, false),
    SurahIndexEntry(36, "يس", "সূরা ইয়াসীন", "ইয়াসীন", 83, true, false),
    SurahIndexEntry(37, "الصافات", "সূরা আস-সাফফাত", "সারিবদ্ধ", 182, true, false),
    SurahIndexEntry(38, "ص", "সূরা সোয়াদ", "সোয়াদ", 88, true, false),
    SurahIndexEntry(39, "الزمر", "সূরা আয-যুমার", "দলবদ্ধ জনতা", 75, true, false),
    SurahIndexEntry(40, "غافر", "সূরা গাফির", "ক্ষমাশীল", 85, true, false),
    SurahIndexEntry(41, "فصلت", "সূরা ফুসসিলাত", "বিস্তারিত বর্ণনা", 54, true, false),
    SurahIndexEntry(42, "الشورى", "সূরা আশ-শূরা", "পরামর্শ", 53, true, false),
    SurahIndexEntry(43, "الزخرف", "সূরা আয-যুখরুফ", "স্বর্ণালঙ্কার", 89, true, false),
    SurahIndexEntry(44, "الدخان", "সূরা আদ-দুখান", "ধোঁয়া", 59, true, false),
    SurahIndexEntry(45, "الجاثية", "সূরা আল-জাসিয়া", "নতজানু", 37, true, false),
    SurahIndexEntry(46, "الأحقاف", "সূরা আল-আহকাফ", "বালুয়া টিলা", 35, true, false),
    SurahIndexEntry(47, "محمد", "সূরা মুহাম্মাদ", "নবী মুহাম্মাদ", 38, false, false),
    SurahIndexEntry(48, "الفتح", "সূরা আল-ফাতহ", "বিজয়", 29, false, false),
    SurahIndexEntry(49, "الحجرات", "সূরা আল-হুজুরাত", "কক্ষসমূহ", 18, false, false),
    SurahIndexEntry(50, "ق", "সূরা ক্বাফ", "ক্বাফ", 45, true, false),
    SurahIndexEntry(51, "الذاريات", "সূরা আয-যারিয়াত", "ধূলি উৎক্ষেপকারী", 60, true, false),
    SurahIndexEntry(52, "الطور", "সূরা আত-তূর", "পর্বত", 49, true, false),
    SurahIndexEntry(53, "النجم", "সূরা আন-নাজম", "নক্ষত্র", 62, true, false),
    SurahIndexEntry(54, "القمر", "সূরা আল-কামার", "চন্দ্র", 55, true, false),
    SurahIndexEntry(55, "الرحمن", "সূরা আর-রাহমান", "পরম দয়ালু", 78, false, false),
    SurahIndexEntry(56, "الواقعة", "সূরা আল-ওয়াকিয়া", "মহাঘটনা", 96, true, false),
    SurahIndexEntry(57, "الحديد", "সূরা আল-হাদীদ", "লোহা", 29, false, false),
    SurahIndexEntry(58, "المجادلة", "সূরা আল-মুজাদালা", "বাদানুবাদকারী", 22, false, false),
    SurahIndexEntry(59, "الحشر", "সূরা আল-হাশর", "সমাবেশ", 24, false, false),
    SurahIndexEntry(60, "الممتحنة", "সূরা আল-মুমতাহিনা", "পরীক্ষিত নারী", 13, false, false),
    SurahIndexEntry(61, "الصف", "সূরা আস-সাফ", "সারি", 14, false, false),
    SurahIndexEntry(62, "الجمعة", "সূরা আল-জুমুআ", "শুক্রবার", 11, false, false),
    SurahIndexEntry(63, "المنافقون", "সূরা আল-মুনাফিকুন", "মুনাফিকরা", 11, false, false),
    SurahIndexEntry(64, "التغابن", "সূরা আত-তাগাবুন", "লাভ-ক্ষতি", 18, false, false),
    SurahIndexEntry(65, "الطلاق", "সূরা আত-তালাক", "তালাক", 12, false, false),
    SurahIndexEntry(66, "التحريم", "সূরা আত-তাহরীম", "নিষিদ্ধকরণ", 12, false, false),
    SurahIndexEntry(67, "الملك", "সূরা আল-মুলক", "সার্বভৌম ক্ষমতা", 30, true, false),
    SurahIndexEntry(68, "القلم", "সূরা আল-কলম", "কলম", 52, true, false),
    SurahIndexEntry(69, "الحاقة", "সূরা আল-হাক্কা", "নিশ্চিত সত্য", 52, true, false),
    SurahIndexEntry(70, "المعارج", "সূরা আল-মাআরিজ", "সোপানসমূহ", 44, true, false),
    SurahIndexEntry(71, "نوح", "সূরা নূহ", "নবী নূহ", 28, true, false),
    SurahIndexEntry(72, "الجن", "সূরা আল-জিন", "জিন", 28, true, false),
    SurahIndexEntry(73, "المزمل", "সূরা আল-মুযযাম্মিল", "বস্ত্রাবৃত", 20, true, false),
    SurahIndexEntry(74, "المدثر", "সূরা আল-মুদ্দাসসির", "চাদরে আবৃত", 56, true, false),
    SurahIndexEntry(75, "القيامة", "সূরা আল-কিয়ামা", "পুনরুত্থান", 40, true, false),
    SurahIndexEntry(76, "الإنسان", "সূরা আল-ইনসান", "মানুষ", 31, false, false),
    SurahIndexEntry(77, "المرسلات", "সূরা আল-মুরসালাত", "প্রেরিত বায়ুসমূহ", 50, true, false),
    SurahIndexEntry(78, "النبأ", "সূরা আন-নাবা", "মহাসংবাদ", 40, true, false),
    SurahIndexEntry(79, "النازعات", "সূরা আন-নাযিআত", "প্রাণ হরণকারী", 46, true, false),
    SurahIndexEntry(80, "عبس", "সূরা আবাসা", "ভ্রুকুটি করলেন", 42, true, false),
    SurahIndexEntry(81, "التكوير", "সূরা আত-তাকভীর", "গুটিয়ে ফেলা", 29, true, false),
    SurahIndexEntry(82, "الانفطار", "সূরা আল-ইনফিতার", "বিদীর্ণ হওয়া", 19, true, false),
    SurahIndexEntry(83, "المطففين", "সূরা আল-মুতাফফিফীন", "মাপে কম দানকারী", 36, true, false),
    SurahIndexEntry(84, "الانشقاق", "সূরা আল-ইনশিকাক", "ফেটে যাওয়া", 25, true, false),
    SurahIndexEntry(85, "البروج", "সূরা আল-বুরুজ", "নক্ষত্রপুঞ্জ", 22, true, false),
    SurahIndexEntry(86, "الطارق", "সূরা আত-তারিক", "রাত্রিগমনকারী", 17, true, false),
    SurahIndexEntry(87, "الأعلى", "সূরা আল-আ'লা", "সর্বোচ্চ", 19, true, true),
    SurahIndexEntry(88, "الغاشية", "সূরা আল-গাশিয়া", "আচ্ছন্নকারী", 26, true, false),
    SurahIndexEntry(89, "الفجر", "সূরা আল-ফজর", "ভোর", 30, true, true),
    SurahIndexEntry(90, "البلد", "সূরা আল-বালাদ", "নগর", 20, true, false),
    SurahIndexEntry(91, "الشمس", "সূরা আশ-শামস", "সূর্য", 15, true, true),
    SurahIndexEntry(92, "الليل", "সূরা আল-লাইল", "রাত্রি", 21, true, true),
    SurahIndexEntry(93, "الضحى", "সূরা আদ-দুহা", "পূর্বাহ্ণ", 11, true, true),
    SurahIndexEntry(94, "الشرح", "সূরা আশ-শারহ", "প্রশস্তকরণ", 8, true, true),
    SurahIndexEntry(95, "التين", "সূরা আত-তীন", "ডুমুর", 8, true, true),
    SurahIndexEntry(96, "العلق", "সূরা আল-আলাক", "জমাট রক্ত", 19, true, true),
    SurahIndexEntry(97, "القدر", "সূরা আল-কদর", "মহিমান্বিত রাত্রি", 5, true, true),
    SurahIndexEntry(98, "البينة", "সূরা আল-বাইয়িনাহ", "সুস্পষ্ট প্রমাণ", 8, false, true),
    SurahIndexEntry(99, "الزلزلة", "সূরা আজ-জালজালাহ", "ভূমিকম্প", 8, false, true),
    SurahIndexEntry(100, "العاديات", "সূরা আল-আদিয়াত", "অশ্বরাজির দল", 11, true, true),
    SurahIndexEntry(101, "القارعة", "সূরা আল-কারিয়াহ", "মহাবিপদ", 11, true, true),
    SurahIndexEntry(102, "التكاثر", "সূরা আত-তাকাসুর", "প্রাচুর্যের প্রতিযোগিতা", 8, true, true),
    SurahIndexEntry(103, "العصر", "সূরা আল-আসর", "যুগ", 3, true, true),
    SurahIndexEntry(104, "الهمزة", "সূরা আল-হুমাযাহ", "পরনিন্দাকারী", 9, true, true),
    SurahIndexEntry(105, "الفيل", "সূরা আল-ফীল", "হাতি", 5, true, true),
    SurahIndexEntry(106, "قريش", "সূরা কুরাইশ", "কুরাইশ গোত্র", 4, true, true),
    SurahIndexEntry(107, "الماعون", "সূরা আল-মাউন", "সাহায্য-সামগ্রী", 7, true, true),
    SurahIndexEntry(108, "الكوثر", "সূরা আল-কাওসার", "প্রাচুর্য", 3, true, true),
    SurahIndexEntry(109, "الكافرون", "সূরা আল-কাফিরুন", "অবিশ্বাসীরা", 6, true, true),
    SurahIndexEntry(110, "النصر", "সূরা আন-নাসর", "সাহায্য", 3, false, true),
    SurahIndexEntry(111, "المسد", "সূরা আল-মাসাদ", "খেজুর-পাতার দড়ি", 5, true, true),
    SurahIndexEntry(112, "الإخلاص", "সূরা আল-ইখলাস", "একনিষ্ঠতা", 4, true, true),
    SurahIndexEntry(113, "الفلق", "সূরা আল-ফালাক", "ভোর", 5, true, true),
    SurahIndexEntry(114, "الناس", "সূরা আন-নাস", "মানুষ", 6, true, true),
)

fun surahIndexEntry(number: Int): SurahIndexEntry? =
    surahIndex.firstOrNull { it.number == number }
