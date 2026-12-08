package top.niunaijun.blackbox.fake.device;

public class DeviceSpoofProfile {
    public final String manufacturer;
    public final String brand;
    public final String model;
    public final String device;
    public final String product;
    public final String fingerprint;
    public final String serial;
    public final String androidId;
    public final boolean simSpoofingEnabled;
    public final String countryPreset;
    public final String simCountryIso;
    public final String networkCountryIso;
    public final String operatorCode;
    public final String carrierName;
    public final int simState;
    public final String imsi;
    public final String iccid;
    public final String phoneNumber;

    public DeviceSpoofProfile(
            String manufacturer,
            String brand,
            String model,
            String device,
            String product,
            String fingerprint,
            String serial,
            String androidId,
            boolean simSpoofingEnabled,
            String countryPreset,
            String simCountryIso,
            String networkCountryIso,
            String operatorCode,
            String carrierName,
            int simState,
            String imsi,
            String iccid,
            String phoneNumber
    ) {
        this.manufacturer = manufacturer;
        this.brand = brand;
        this.model = model;
        this.device = device;
        this.product = product;
        this.fingerprint = fingerprint;
        this.serial = serial;
        this.androidId = androidId;
        this.simSpoofingEnabled = simSpoofingEnabled;
        this.countryPreset = countryPreset;
        this.simCountryIso = simCountryIso;
        this.networkCountryIso = networkCountryIso;
        this.operatorCode = operatorCode;
        this.carrierName = carrierName;
        this.simState = simState;
        this.imsi = imsi;
        this.iccid = iccid;
        this.phoneNumber = phoneNumber;
    }
}
