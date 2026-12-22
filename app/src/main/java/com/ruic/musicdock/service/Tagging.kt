package com.ruic.musicdock.service

import com.ruic.musicdock.core.Logs
import com.ruic.musicdock.core.Track
import java.io.File

/**
 * 音频元数据与封面写入。失败不影响下载本身。
 *
 * 对应上游：musicdock/tagging.py（mutagen → jaudiotagger）
 *
 * ⚠️ 移植风险点：
 * jaudiotagger 依赖 java.nio 与部分桌面 JDK 能力，在 Android 上并非 100% 兼容。
 * 因此这里**所有入口都用 catch (Throwable) 兜住**——一旦标签库不可用，
 * 下载流程照常完成，只是文件没有内嵌标签。这与上游「失败不影响下载本身」的语义一致。
 */
object Tagging {

    /** 读取真实音频时长（秒）；读不出返回 0。 */
    fun readDuration(file: File): Double = try {
        val audio = org.jaudiotagger.audio.AudioFileIO.read(file)
        audio.audioHeader?.trackLength?.toDouble() ?: 0.0
    } catch (t: Throwable) {
        Logs.w("读取时长失败（${file.name}）：${t.message}")
        0.0
    }

    /** 从已下载的文件里读内嵌封面，读不到返回空数组。 */
    fun readCover(file: File): ByteArray = try {
        val audio = org.jaudiotagger.audio.AudioFileIO.read(file)
        val artwork = audio.tag?.firstArtwork
        artwork?.binaryData ?: ByteArray(0)
    } catch (t: Throwable) {
        ByteArray(0)
    }

    /** 从已下载的文件里读内嵌歌词，读不到返回空串。 */
    fun readLyrics(file: File): String = try {
        val audio = org.jaudiotagger.audio.AudioFileIO.read(file)
        audio.tag?.getFirst(org.jaudiotagger.tag.FieldKey.LYRICS)?.trim() ?: ""
    } catch (t: Throwable) {
        ""
    }

    /** 把标题、艺术家、专辑、封面、歌词写进文件标签。 */
    fun embedMetadata(
        file: File,
        track: Track,
        lyrics: String = "",
        cover: ByteArray = ByteArray(0),
    ): Boolean {
        return try {
            val audio = org.jaudiotagger.audio.AudioFileIO.read(file)
            val tag = audio.tagOrCreateAndSetDefault ?: return false

            tag.setField(org.jaudiotagger.tag.FieldKey.TITLE, track.title)
            tag.setField(org.jaudiotagger.tag.FieldKey.ARTIST, track.artistText)
            if (track.album.isNotEmpty()) {
                tag.setField(org.jaudiotagger.tag.FieldKey.ALBUM, track.album)
            }
            if (lyrics.isNotEmpty()) {
                tag.setField(org.jaudiotagger.tag.FieldKey.LYRICS, lyrics)
            }

            if (cover.isNotEmpty()) {
                addCover(tag, cover)
            }

            audio.commit()
            true
        } catch (t: Throwable) {
            // 标签写失败不能拖垮下载：上游同样是 try/except 返回 False
            Logs.w("写入标签失败（${file.name}）：${t::class.simpleName} ${t.message}")
            false
        }
    }

    /**
     * 写入封面。
     *
     * **为什么不用 ArtworkFactory.createArtworkFromFile**：
     * 它的通用实现（StandardArtwork）会引用 java.awt.Graphics2D / BufferedImage 解析图片尺寸。
     * Android 上没有 java.awt，运行到就抛 NoClassDefFoundError。
     * jaudiotagger 自带 AndroidArtwork（用 BitmapFactory），这里优先用它。
     */
    private fun addCover(tag: org.jaudiotagger.tag.Tag, cover: ByteArray) {
        try {
            val artwork = org.jaudiotagger.tag.images.AndroidArtwork()
            artwork.setBinaryData(cover)
            artwork.setMimeType(CoverService.coverMime(CoverService.coverExtension(cover)))
            artwork.setDescription("Cover")
            artwork.setPictureType(3)
            // 解析宽高失败不影响数据本身，忽略即可
            runCatching { artwork.setImageFromData() }
            tag.addField(artwork)
            return
        } catch (t: Throwable) {
            Logs.w("AndroidArtwork 不可用，改用通用实现：${t.message}")
        }

        // 兜底：通用工厂（可能走 awt）。失败就放弃封面，不影响标题/歌手/歌词写入。
        try {
            val temp = File.createTempFile("cover_", ".img", null)
            try {
                temp.writeBytes(cover)
                tag.addField(
                    org.jaudiotagger.tag.images.ArtworkFactory.createArtworkFromFile(temp)
                )
            } finally {
                runCatching { temp.delete() }
            }
        } catch (t: Throwable) {
            Logs.w("封面写入失败（已跳过）：${t.message}")
        }
    }

    /** 把 .lrc 写到音频旁边（临时目录内，随后由 DownloadManager 一并落盘）。 */
    fun saveLrc(audioFile: File, lrc: String): File? {
        if (lrc.isBlank()) return null
        val target = File(audioFile.parentFile, audioFile.nameWithoutExtension + ".lrc")
        return try {
            target.writeText(lrc, Charsets.UTF_8)
            target
        } catch (e: Exception) {
            Logs.w("写入歌词文件失败：${e.message}")
            null
        }
    }
}
