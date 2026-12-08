package com.sololatino

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class SoloLatinoPlugin : Plugin() {
    override fun load(context: Context) {
        SoloLatinoWeb.attach(context)
        // <-- ESTA LÍNEA ES OBLIGATORIA
        registerMainAPI(SoloLatino())

        registerExtractorAPI(MinochinosExtractorV2())
        registerExtractorAPI(DhtpreCom())
        registerExtractorAPI(DingtezuniCom())
        registerExtractorAPI(Ryderjet())
        registerExtractorAPI(VidHideHub())
        registerExtractorAPI(VidHidePro1())
        registerExtractorAPI(VidHidePro2())
        registerExtractorAPI(VidHidePro3())
        registerExtractorAPI(VidHidePro4())
        registerExtractorAPI(VidHidePro5())
        registerExtractorAPI(VidHidePro6())
        registerExtractorAPI(Smoothpre())
        registerExtractorAPI(Peytonepre())
        registerExtractorAPI(FileMoon2())
        registerExtractorAPI(FileMoonIn())
        registerExtractorAPI(FileMoonSx())
        registerExtractorAPI(Bysedikamoum())
        registerExtractorAPI(DoodExtractor())
        registerExtractorAPI(F75s())
        registerExtractorAPI(PlayHydrax())
        registerExtractorAPI(HglinkToCineMM())
        registerExtractorAPI(Dhcplay())
        registerExtractorAPI(CineMMExtractor())
        registerExtractorAPI(HgplayCDN())
        registerExtractorAPI(Habetar())
        registerExtractorAPI(Yuguaab())
        registerExtractorAPI(Guxhag())
        registerExtractorAPI(Auvexiug())
        registerExtractorAPI(Xenolyzb())
        registerExtractorAPI(Haxloppd())
        registerExtractorAPI(Cavanhabg())
        registerExtractorAPI(DumbalagCineMM())
        registerExtractorAPI(Uasopt())
        registerExtractorAPI(VoeExtractor())
    }
}