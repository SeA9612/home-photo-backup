package com.homephotobackup.app.net

/** 통신규약.md 와 같은 값. 규약을 바꾸면 PC 프로그램과 함께 바꾼다. */
object Protocol {
    const val VERSION = 1
    const val DISCOVERY_PORT = 47820
    const val HTTPS_PORT = 47821
}

sealed interface ApiError {
    /** PC 프로그램이 오류로 답함. message는 PC가 보낸 한국어 안내문. */
    data class Server(
        val status: Int,
        val code: String,
        val message: String,
        val remainingAttempts: Int?,
    ) : ApiError

    /** 등록할 때 저장한 PC 인증서와 다름. 안전을 위해 연결하지 않는다. */
    data object CertificateChanged : ApiError

    /** PC에 닿지 못함(꺼짐, 다른 네트워크, 주소 틀림 등). */
    data class Network(val detail: String) : ApiError
}

sealed interface ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>
    data class Fail(val error: ApiError) : ApiResult<Nothing>
}
