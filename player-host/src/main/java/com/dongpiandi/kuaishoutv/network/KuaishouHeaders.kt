package com.dongpiandi.kuaishoutv.network

const val KUAISHOU_ORIGIN = "https://www.kuaishou.com/"

// Kuaishou's GraphQL rejects the default okhttp UA: without a browser UA the service
// answers data.visionNewRecoFeed = null ("Cannot read property 'map' of undefined").
const val KUAISHOU_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

