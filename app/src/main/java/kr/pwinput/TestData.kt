package kr.pwinput

import java.security.SecureRandom

/** 시험용 가짜 데이터. 값은 모두 지어낸 것이고 test=true 로 표시해 한 번에 지울 수 있다. */
object TestData {
    private val sites = listOf("김포" to "gimpo", "양주" to "yangju", "동두천" to "ddc", "파주" to "paju", "의정부" to "ujb")
    private val mids = listOf(
        "녹취 서버", "컬러링 서버", "IPT 교환기", "SCM 관리 PC", "와이파이 컨트롤러",
        "방화벽", "L3 스위치", "과금 서버", "ARS 서버", "CID 서버",
        "팩스 서버", "메신저 서버", "NAS 백업", "CCTV 녹화기", "원격 접속 PC",
    )
    private val leaves = listOf("웹페이지", "윈도우", "관리자", "원격 데스크톱", "DB")
    private val rnd = SecureRandom()
    private const val CHARS = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789!@#\$%^&*"

    private fun pw(): String = "Fake" + (1..8).map { CHARS[rnd.nextInt(CHARS.length)] }.joinToString("")

    fun make(): List<Entry> {
        val out = ArrayList<Entry>()
        for ((site, en) in sites) {
            val top = Entry(name = site, user = "${en}_admin", pw = pw(), memo = "시험용 가짜 데이터", test = true)
            out += top
            mids.forEachIndexed { i, m ->
                val n = "%02d".format(i + 1)
                val mid = Entry(parent = top.id, name = m, user = "${en}_s$n", pw = pw(), test = true)
                out += mid
                leaves.forEachIndexed { j, l ->
                    out += Entry(parent = mid.id, name = l, user = "${en}_s${n}_${j + 1}", pw = pw(), test = true)
                }
            }
        }
        return out
    }
}
