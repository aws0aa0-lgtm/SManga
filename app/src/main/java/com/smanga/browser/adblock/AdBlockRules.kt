package com.smanga.browser.adblock

/**
 * Curated high-impact ad, tracker, popunder, redirect, and manga-site ad network rules.
 * Users can also fetch fresh EasyList/StevenBlack hosts lists at runtime from Shield Settings.
 */
object AdBlockRules {

    val AD_DOMAINS: Set<String> = hashSetOf(
        // Major Ad Networks
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com",
        "pagead2.googlesyndication.com", "tpc.googlesyndication.com", "ads.google.com",
        "admob.com", "adnxs.com", "adsrvr.org", "rubiconproject.com", "pubmatic.com",
        "openx.net", "casalemedia.com", "criteo.com", "criteo.net", "outbrain.com",
        "taboola.com", "mgid.com", "revcontent.com", "zergnet.com", "sharethrough.com",
        "advertising.com", "adroll.com", "media.net", "contextweb.com", "bidswitch.net",
        "smartadserver.com", "yieldmo.com", "triplelift.com", "indexexchange.com",
        "sovrn.com", "lijit.com", "teads.tv", "gumgum.com", "kargo.com",
        "amazon-adsystem.com", "aax.amazon-adsystem.com", "fls-na.amazon-adsystem.com",
        "ads.yahoo.com", "adtech.de", "quantserve.com", "quantcount.com", "scorecardresearch.com",
        "bluekai.com", "demdex.net", "krxd.net", "rlcdn.com", "tapad.com",
        "branch.io", "app.link", "appsflyer.com", "adjust.com", "kochava.com",
        "adcolony.com", "unityads.unity3d.com", "chartboost.com", "vungle.com", "applovin.com",
        "ironsrc.com", "fyber.com", "mopub.com", "inmobi.com", "tapjoy.com",

        // Manga / Manhwa / Anime Aggresive Popunder & Redirect Networks
        "popads.net", "popcash.net", "propellerads.com", "propellerclick.com",
        "adsterra.com", "highperformanceformat.com", "highcpmrevenuegate.com",
        "profitabledisplaynetwork.com", "effectivegatecpm.com", "pl23.effectivegatecpm.com",
        "exoclick.com", "exosrv.com", "realsrv.com", "syndication.exoclick.com",
        "juicyads.com", "trafficjunky.net", "trafficstars.com", "ero-advertising.com",
        "hilltopads.com", "hilltopads.net", "monetag.com", "alwingulla.com",
        "otieu.com", "ouo.io", "shrinkearn.com", "adf.ly", "shorte.st",
        "clickadu.com", "clickaine.com", "galaksion.com", "evadav.com", "richpush.co",
        "richads.com", "pushground.com", "pushengage.com", "onesignal.com",
        "onclkds.com", "onclickalgo.com", "onclickmax.com", "onclickmega.com",
        "onclicksuper.com", "onmarshtompor.com", "acscdn.com", "a-ads.com",
        "coinzilla.com", "bitmedia.io", "adbit.co", "mellowads.com",
        "ad-maven.com", "admaven.com", "d1m1v2a1n1.cloudfront.net",
        "zeroredirect.com", "whos.amung.us", "histats.com", "statcounter.com",
        "tsyndicate.com", "magsrv.com", "pemsrv.com", "a.magsrv.com", "s.magsrv.com",
        "reimageplus.com", "syndication.realsrv.com", "a.realsrv.com",
        "go.oclasrv.com", "oclasrv.com", "deloton.com", "dolohen.com",
        "vebadu.com", "vungle.com", "yllix.com", "bidsxchange.com",
        "undertone.com", "spotxchange.com", "springserve.com", "connatix.com",
        "primis.tech", "vidoomy.com", "anyclip.com", "ex.co", "playbuzz.com",
        "disq.us", "disqusads.com", "j.w55c.net", "bidr.io", "adform.net",
        "adskeeper.com", "adskeeper.co.uk", "idealmedia.io", "lentainform.com",
        "newsmaxfeednetwork.com", "nativo.com", "ntv.io", "lockerdome.com",
        "pub.network", "playwire.com", "venatusmedia.com", "nitropay.com",
        "freestar.com", "mediavine.com", "adthrive.com", "ezoic.net", "ezodn.com",
        "snigelweb.com", "ramp.com", "intergi.com", "buysellads.com", "carbonads.net",
        "srv.carbonads.net", "serving-sys.com", "eyeota.net", "mathtag.com",
        "mookie1.com", "dotomi.com", "everesttech.net", "turn.com", "rfihub.com",
        "imrworldwide.com", "moatads.com", "doubleverify.com", "iasds01.com",
        "adsafeprotected.com", "agkn.com", "crwdcntrl.net", "exelator.com",
        "lotame.com", "nexac.com", "omtrdc.net", "2o7.net", "adobedtm.com",
        "assets.adobedtm.com", "pixel.advertising.com", "an.facebook.com",
        "ads.twitter.com", "ads-api.twitter.com", "analytics.tiktok.com",
        "ads.tiktok.com", "mc.yandex.ru", "an.yandex.ru", "ad.mail.ru",
        "top-fwz1.mail.ru", "hm.baidu.com", "pos.baidu.com", "cpro.baidu.com",
        "bdstatic.com", "doubleclick-cn.net", "pangle-global.com", "adx.adxcel.com",
        "betterbanners.com", "bidgear.com", "bidvertiser.com", "chitika.net",
        "clicksor.com", "cpmstar.com", "epicgames-ads.com", "fastclick.net",
        "valueclick.com", "tribalfusion.com", "exponential.com", "zedo.com",
        "infolinks.com", "kontera.com", "vibrantmedia.com", "skimresources.com",
        "viglink.com", "sovrn.co", "yieldlab.net", "improvedigital.com",
        "smartclip.net", "stickyadstv.com", "lkqd.net", "aniview.com",
        "brid.tv", "cedexis.com", "crazyegg.com", "hotjar.com", "fullstory.com",
        "mouseflow.com", "inspectlet.com", "luckyorange.com", "clarity.ms",
        "mixpanel.com", "amplitude.com", "segment.io", "segment.com",
        "heap.io", "heapanalytics.com", "intercom.io", "drift.com",
        "zendesk.com", "olark.com", "tawk.to", "crisp.chat", "smartsupp.com",
        "jivochat.com", "popin.cc", "dable.io", "genieessp.com", "i-mobile.co.jp",
        "microad.jp", "ad-stir.com", "nend.net", "fluct.jp", "logly.co.jp",
        "popunder.net", "popmyads.com", "adxpansion.com", "plugRush.com", "plugrush.com",
        "trafficfactory.biz", "exdynsrv.com", "tsyndicate.com", "curiositystream-ads.com",
        "adspyglass.com", "traffichunt.com", "kadam.net", "propellerads.net",
        "pushance.com", "izooto.com", "webpushs.com", "pushcrew.com", "gravitec.net",
        "notix.io", "dwin1.com", "awin1.com", "cj.com", "dpbolvw.net",
        "jdoqocy.com", "tkqlhce.com", "anrdoezrs.net", "linksynergy.com",
        "rakutenadvertising.com", "shareasale.com", "impact.com", "impactradius.com",
        "partnerize.com", "pepperjam.com", "avantlink.com", "refersion.com",
        "adk2x.com", "ad4game.com", "adblade.com", "adcash.com", "adfunky.com",
        "adition.com", "adlightning.com", "admixer.net", "adnium.com",
        "adreactor.com", "adsboosters.xyz", "adscompass.com", "adserver.juicyads.com",
        "adsninja.ca", "adstanding.com", "adtrue.com", "advertica.com",
        "adx1.com", "adyoulike.com", "afp.admetricspro.com", "aflt.market.yandex.ru",
        "am15.net", "antivirus-alert.com", "aralego.com", "atdmt.com",
        "avazutracking.net", "b.scorecardresearch.com", "bannersnack.com",
        "bebi.com", "biddingx.com", "bnmla.com", "bs.serving-sys.com",
        "bttrack.com", "c.bing.com", "cdn.taboola.com", "cdn.popcash.net",
        "cdn.popads.net", "ck.getcookiestxt.com", "clksite.com", "cpx.to",
        "crsspxl.com", "d.adroll.com", "d1.openx.org", "data.mistat.xiaomi.com",
        "delivery.adrecover.com", "dtscout.com", "e.dtscout.com", "engine.4dsply.com",
        "eu-u.openx.net", "fastlane.rubiconproject.com", "fc.yahoo.com",
        "g2.gumgum.com", "geo.moatads.com", "go.padstm.com", "go.ad2up.com",
        "google-analytics.com", "googletagmanager.com", "googletagservices.com",
        "ssl.google-analytics.com", "www.google-analytics.com", "stats.g.doubleclick.net",
        "securepubads.g.doubleclick.net", "ad.doubleclick.net", "m.doubleclick.net",
        "mediavisor.doubleclick.net", "cm.g.doubleclick.net", "g.doubleclick.net"
    )

    val TRACKER_DOMAINS: Set<String> = hashSetOf(
        "google-analytics.com", "googletagmanager.com", "googletagservices.com",
        "connect.facebook.net", "pixel.facebook.com", "graph.facebook.com",
        "analytics.google.com", "scorecardresearch.com", "quantserve.com",
        "hotjar.com", "clarity.ms", "fullstory.com", "mixpanel.com", "amplitude.com",
        "segment.io", "segment.com", "mouseflow.com", "crazyegg.com",
        "histats.com", "statcounter.com", "mc.yandex.ru", "hm.baidu.com",
        "appsflyer.com", "adjust.com", "branch.io", "kochava.com",
        "omtrdc.net", "demdex.net", "bluekai.com", "krxd.net", "doubleverify.com"
    )

    val URL_PATH_PATTERNS: List<String> = listOf(
        "/ads/", "/adserver", "/adservice", "/popunder", "/popup.js",
        "/pagead/", "/adsbygoogle", "/doubleclick", "/banner_ad", "/banners/ads",
        "/prebid", "/gpt/pubads", "/sponsor/", "/sponsored/", "/tracking/pixel",
        "/analytics.js", "/gtag/js", "/fbevents.js", "/taboola", "/outbrain",
        "/mgid.", "/adsterra", "/exoclick", "/propellerads", "/popads",
        "/monetag", "/hilltopads", "/clickadu", "/ad-delivery", "/admanager",
        "show_ads.js", "ads.js?", "/js/ads.js", "/advertisement", "/ad_banner"
    )

    /** Generic safe CSS cosmetic hiding rules for ads, popups & manga overlays */
    val COSMETIC_CSS: String = """
        ins.adsbygoogle,
        .adsbygoogle,
        [id^="google_ads_"],
        [id^="div-gpt-ad"],
        [class*="ad-banner"],
        [class*="ad_banner"],
        [class*="ads-container"],
        [class*="ad-container"],
        [class*="ad-wrapper"],
        [class*="ad-slot"],
        [class*="ad-overlay"],
        [class*="popup-ad"],
        [class*="pop-under"],
        [id*="taboola"],
        [id*="outbrain"],
        [class*="taboola"],
        [class*="outbrain"],
        [class*="mgid"],
        .mgbox,
        .exo-ipp,
        iframe[src*="doubleclick"],
        iframe[src*="googlesyndication"],
        iframe[src*="exoclick"],
        iframe[src*="juicyads"],
        iframe[src*="adsterra"],
        iframe[src*="popads"],
        iframe[src*="highperformanceformat"],
        a[href*="effectivegatecpm"],
        a[href*="highcpmrevenuegate"],
        div[data-ad-slot],
        div[data-google-query-id],
        .floating-ad,
        .sticky-ad,
        #sticky-ad,
        .bottom-ad,
        .top-ad {
            display: none !important;
            visibility: hidden !important;
            height: 0 !important;
            min-height: 0 !important;
            max-height: 0 !important;
            overflow: hidden !important;
            pointer-events: none !important;
        }
    """.trimIndent()
}
