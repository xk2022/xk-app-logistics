package com.xksystem.logistics.tms.driver;

/** Engineering failure reason. A test bridge must label its envelope NON_FORMAL. */
public final class DriverExecutionFailure extends RuntimeException {
    private final int status;
    private final String code;
    private final Long currentVersion;
    public DriverExecutionFailure(int status,String code,String message,Long currentVersion) {
        super(message);this.status=status;this.code=code;this.currentVersion=currentVersion;
    }
    public int status(){return status;}
    public String code(){return code;}
    public Long currentVersion(){return currentVersion;}
    public static DriverExecutionFailure conflict(String code,String message){return new DriverExecutionFailure(409,code,message,null);}
    public static DriverExecutionFailure missing(){return new DriverExecutionFailure(404,"NOT_FOUND","找不到可存取的本人任務",null);}
    public static DriverExecutionFailure invalid(String message){return new DriverExecutionFailure(400,"INVALID_REQUEST",message,null);}
    public static DriverExecutionFailure version(long actual){return new DriverExecutionFailure(409,"VERSION_CONFLICT","執行版本已更新，請重新讀取",actual);}
}
