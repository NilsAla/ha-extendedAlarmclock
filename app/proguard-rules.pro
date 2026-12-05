# Keep Paho MQTT classes intact if minification is ever enabled
-keep class org.eclipse.paho.client.mqttv3.** { *; }
-dontwarn org.eclipse.paho.client.mqttv3.**
