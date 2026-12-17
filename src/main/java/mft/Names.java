package mft;

final class Names {
 private Names(){}
 static boolean valid(String s){return s!=null&&s.matches("[\\p{L}\\p{N}_-][\\p{L}\\p{N}_. ()-]{0,199}")&&!s.endsWith(".")&&!s.endsWith(" ");}
}
