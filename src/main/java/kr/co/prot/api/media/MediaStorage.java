package kr.co.prot.api.media;

/** 사진 파일 저장소. 운영은 S3, 로컬과 시험은 폴더. 키는 Spatie 와 같은 {media id}/{파일}, {media id}/conversions/{파일} */
public interface MediaStorage {

    void put(String key, byte[] data, String contentType);

    /** 접두사(예: "12/") 아래 모든 파일을 지운다 (원본과 변환본). 없으면 아무 일도 없다 */
    void deleteAll(String prefix);

    /** 시험과 점검용 */
    boolean exists(String key);
}
